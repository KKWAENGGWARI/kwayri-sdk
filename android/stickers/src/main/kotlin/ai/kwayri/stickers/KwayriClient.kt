package ai.kwayri.stickers

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.os.Bundle
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.suspendCoroutine

object Kwayri {
    @Volatile
    private var defaultConfig: KwayriConfig = KwayriConfig()

    @Volatile
    private var defaultInstance: KwayriClient? = null

    fun configure(config: KwayriConfig) {
        val old = synchronized(this) {
            val previous = defaultInstance
            defaultConfig = config
            defaultInstance = null
            previous
        }
        try {
            old?.close()
        } catch (_: Throwable) {
        }
    }

    fun defaultClient(context: Context): KwayriClient {
        defaultInstance?.let { return it }
        synchronized(this) {
            defaultInstance?.let { return it }
            val created = KwayriClient(context.applicationContext, defaultConfig)
            defaultInstance = created
            return created
        }
    }

    internal fun resetForTesting() {
        synchronized(this) {
            defaultConfig = KwayriConfig()
            defaultInstance = null
        }
    }
}

/**
 * Sticker client (CACHE.md 판 3 · DELIVERY.md · ASSET.md 판 3).
 *
 * Reads the public delivery v2: one root (`data/version.json`, checked at most once a day with ETag/304), the
 * language-neutral base, **one** language file for the device language and pack details only when needed. Image
 * addresses are opaque codes decoded on the device. Reading is cache-first; every network, parse, decode and storage
 * failure ends in the last good copy or an empty slot — only `WITHDRAWN` and a first-run `NETWORK` reach the app.
 */
class KwayriClient internal constructor(
    cacheDir: File?,
    val config: KwayriConfig,
    private val transport: HttpTransport,
    private val clock: () -> Long,
    private val logger: (String) -> Unit,
    private val deviceTags: () -> List<String> = { LocaleChain.deviceTags() },
    jitter: Double = Math.random() * 0.1,
    cacheDirOf: (() -> File)? = null,
    /** Set on a language view made by [forLang]: the client whose telemetry, image caches and recent list it shares (R46). */
    private val parent: KwayriClient? = null,
    private val packageName: String? = null,
    private val isDebugBuild: Boolean = true
) {
    constructor(context: Context, config: KwayriConfig = KwayriConfig()) : this(
        cacheDir = null,
        cacheDirOf = if (config.cacheEnabled) {
            val app = context.applicationContext
            { File(app.cacheDir, "kwayri") }
        } else {
            null
        },
        config = config,
        transport = HttpUrlConnectionTransport(config.connectTimeoutMs, config.readTimeoutMs),
        clock = { System.currentTimeMillis() },
        logger = { msg ->
            try {
                Log.w("kwayri", msg)
            } catch (_: Throwable) {
            }
        },
        packageName = try {
            context.applicationContext.packageName
        } catch (_: Throwable) {
            null
        },
        isDebugBuild = try {
            (context.applicationContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        } catch (_: Throwable) {
            false
        }
    ) {
        registerForegroundLifecycle(context.applicationContext)
    }

    val origin: String = config.origin.trimEnd('/')
    val site: String = config.site.trimEnd('/')
    val apiOrigin: String = config.apiOrigin.trimEnd('/')
    val appId: String? = config.appId?.trim()?.takeIf { it.isNotEmpty() }
    private val isDevMode: Boolean = config.dev ?: isDebugBuild
    private val rootRequestPath: String = if (appId != null) {
        val pkgPart = packageName?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { "&pkg=${LocaleChain.encodeUriComponent(it)}" } ?: ""
        "${RootDoc.PATH}?app=${LocaleChain.encodeUriComponent(appId)}$pkgPart"
    } else {
        RootDoc.PATH
    }
    val isKeyMode: Boolean = !config.key.isNullOrBlank()

    /** The client language (CACHE.md §3.1): matched against the catalog's `langs` once known. Re-read when the app comes to the foreground. */
    @Volatile
    private var langOverride: String? = config.lang?.takeIf { it.isNotBlank() }

    @Volatile
    var lang: String = LocaleChain.pickLanguage(requestedTags())
        private set

    val localeChain: List<String>
        get() = LocaleChain.languageChain(lang, langList())

    private val initialJitter: Double = jitter
    private val refreshEveryMs: Long =
        (config.refreshIntervalMs.coerceAtLeast(0L) * (1.0 + jitter.coerceIn(0.0, 0.1))).toLong()
    private val dataTimeoutMs: Long = config.readTimeoutMs.toLong().coerceAtLeast(1L)
    private val rootTimeoutMs: Long = minOf(ROOT_TIMEOUT_MS, dataTimeoutMs)

    // Resolved lazily on a worker thread: building the client (often on the UI thread) touches no disk.
    private val cacheRootOf: (() -> File)? = when {
        cacheDir != null -> ({ cacheDir })
        else -> cacheDirOf
    }

    private val rawStorage: KwayriStorage? = when {
        !config.cacheEnabled -> null
        config.storage != null -> config.storage
        cacheRootOf != null -> FileKwayriStorage({ File(cacheRootOf.invoke(), "kv") })
        else -> null
    }

    private val storage: KwayriStorage? = rawStorage?.let { s ->
        if (origin == KwayriConfig.DEFAULT_ORIGIN) s else PrefixKwayriStorage(s, "$origin|")
    }

    // A language view (parent != null) only reads its own language file: telemetry, both image caches and the recent
    // list are the parent's (one sender, one disk LRU over one folder, one recent list for every picker language).
    private val isDerivedLangClient: Boolean get() = parent != null

    private val telemetry: KwayriTelemetry? = parent?.telemetry
        ?: if (config.telemetry.enabled) {
            val effectiveTelemetry = if (config.telemetry.project.isNullOrBlank() && appId != null) {
                config.telemetry.copy(project = appId)
            } else {
                config.telemetry
            }
            createTelemetry(effectiveTelemetry, origin, lang, config.key)
        } else {
            null
        }

    internal val diskMedia: DiskMediaLruCache? = parent?.diskMedia
        ?: if (config.cacheEnabled && cacheRootOf != null) {
            DiskMediaLruCache({ File(cacheRootOf.invoke(), "media") }, config.maxDiskMediaBytes)
        } else {
            null
        }

    private val memoryMedia: MemoryLruCache<String, DecodedStickerMedia> =
        parent?.memoryMedia ?: MemoryLruCache(config.maxMemoryImages)
    private val listeners = CopyOnWriteArrayList<(KwayriChange) -> Unit>()
    private val langClientsLock = Any()
    private val langClients = HashMap<String, KwayriClient>()
    private val executor = ThreadPoolExecutor(
        8, 8, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ) { r -> Thread(r, "kwayri-io").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    // 팩의 공식 움직임(변형 파일)을 나눠 읽는 전용 일꾼(동시 MOTION_PARALLEL개). collectionSync가 executor 위에서 돌며
    // 기다리므로 같은 executor에 넣으면 서로를 기다리다 멈출 수 있어 따로 둔다. 쉬면 스레드는 사라진다.
    private val motionPool = ThreadPoolExecutor(
        MOTION_PARALLEL, MOTION_PARALLEL, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ) { r -> Thread(r, "kwayri-motion").apply { isDaemon = true } }.apply { allowCoreThreadTimeOut(true) }

    // --- State (guarded by `lock`) ---
    private val lock = Any()
    private val loadLock = Any()
    private var loaded = false
    private var root: RootDoc? = null
    private var rootEtag: String? = null
    private var checkedAt = 0L
    private var failAt = 0L
    private var failWaitMs = 0L
    private var rateLimitedAt = 0L
    private var rateLimitWaitMs = 0L
    private var diskRootSynced = true
    private var base: BaseFile? = null
    private var langFile: LangFile? = null
    private val packs = lruMap<String, PackDetail>(MAX_MEMORY_JSON)
    private var withdrawnHash: String? = null
    private var variantIndex: Pair<String, JSONObject>? = null
    private val manifests = lruMap<String, Pair<String, JSONObject>>(MAX_MEMORY_JSON)
    private val fileFailUntil = HashMap<String, Long>()
    private var warnedVersion = false
    @Volatile
    private var authErrorCode: KwayriErrorCode? = null
    @Volatile
    private var warnedDevNoAppId = false

    @Volatile
    private var withdrawnCache: SearchEngine.WithdrawnSet = SearchEngine.WithdrawnSet()

    @Volatile
    private var usedData = false

    @Volatile
    private var closed = false

    @Volatile
    private var mediaPausedAt = 0L

    @Volatile
    private var mediaPauseMs = 0L

    private var lifecycleApp: Application? = null
    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null

    private class InFlight<T> {
        val latch = CountDownLatch(1)

        @Volatile
        var value: T? = null

        fun complete(v: T) {
            value = v
            latch.countDown()
        }

        fun await(): T? {
            latch.await()
            return value
        }
    }

    private val flightLock = Any()
    private val flights = HashMap<String, InFlight<Any?>>()

    private fun registerForegroundLifecycle(appContext: Context) {
        val app = appContext as? Application ?: return
        val startedActivities = AtomicInteger(0)
        val callbacks = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityStarted(activity: Activity) {
                if (startedActivities.getAndIncrement() == 0) onAppForeground()
            }

            override fun onActivityStopped(activity: Activity) {
                if (startedActivities.decrementAndGet() < 0) startedActivities.set(0)
            }

            override fun onActivityCreated(a: Activity, s: Bundle?) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(a: Activity) {}
        }
        try {
            app.registerActivityLifecycleCallbacks(callbacks)
            lifecycleApp = app
            lifecycleCallbacks = callbacks
        } catch (_: Throwable) {
        }
    }

    /**
     * Called when the app comes to the foreground (registered automatically when built from a Context).
     * Re-reads the device language (swapping only the language file when it changed) and, if this run already
     * used sticker data, checks the catalog when the last check is older than the refresh interval.
     */
    fun onAppForeground() {
        if (closed) return
        try {
            executor.execute {
                safely(Unit) {
                    ensureLoaded()
                    relocalize()
                    if (usedData && shouldCheck(clock())) runCheck()
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Changes the client language in place (no new client): `null` follows the device language again.
     * The base stays; only the language file is swapped (downloaded if needed) and subscribers are told.
     * Never throws.
     */
    fun setLang(lang: String?) {
        langOverride = lang?.takeIf { it.isNotBlank() }
        if (closed) {
            this.lang = LocaleChain.pickLanguage(requestedTags(), langList())
            return
        }
        try {
            executor.execute { safely(Unit) { ensureLoaded(); relocalize() } }
        } catch (_: Throwable) {
            this.lang = LocaleChain.pickLanguage(requestedTags(), langList())
        }
    }

    /**
     * Returns a language view for [requestedLang]: the same configuration (origin, site, key, cache/storage, transport)
     * and this client's telemetry, image caches and recent list — only the language file differs. Returns `this` when
     * [requestedLang] is null/blank or already matches this client's language; otherwise one view per language.
     */
    internal fun forLang(requestedLang: String?): KwayriClient {
        val raw = requestedLang?.trim()?.takeIf { it.isNotEmpty() } ?: return this
        val target = LocaleChain.matchLanguage(raw, langList()) ?: raw
        if (target == this.lang) return this
        return synchronized(langClientsLock) {
            langClients.getOrPut(target) {
                KwayriClient(
                    cacheDir = null,
                    config = config.copy(lang = target),
                    transport = transport,
                    clock = clock,
                    logger = logger,
                    deviceTags = deviceTags,
                    jitter = initialJitter,
                    cacheDirOf = cacheRootOf,
                    parent = this,
                    packageName = packageName,
                    isDebugBuild = isDebugBuild
                )
            }
        }
    }

    fun attribution(): Attribution = Attribution.DEFAULT

    fun subscribe(listener: (KwayriChange) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    private fun notifySubscribers(change: KwayriChange) {
        for (l in listeners) {
            try {
                l(change)
            } catch (_: Throwable) {
            }
        }
    }

    fun isWithdrawn(id: String): Boolean {
        return withdrawnCache.isWithdrawn(id, ToAsset.packOfSticker(id))
    }

    fun isVariantWithdrawn(variantId: String): Boolean {
        return withdrawnCache.isVariantWithdrawn(variantId)
    }

    fun logWithdrawnWarning(id: String) {
        logger("[kwayri] sticker $id is no longer available")
    }

    /**
     * Opt-in usage signal hook (TELEMETRY.md).
     * Records nothing unless configured with `telemetry = true` / `TelemetryConfig(enabled = true)`
     * and a telemetry sender is active. Never blocks or throws.
     */
    fun signal(type: String, data: TelemetrySignalData = TelemetrySignalData()): Boolean {
        return try {
            telemetry?.record(type, data) ?: false
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * Stops background checks and the worker threads, removes the foreground (activity lifecycle) callback,
     * releases listeners and stops/clears any active telemetry queue. Calls made after close still answer
     * (from the cache, on a short-lived thread) and never throw because of the close.
     */
    fun close() {
        if (closed) return // 두 번째 close는 아무것도 하지 않는다(닫힌 클라이언트가 다른 클라이언트의 최근 목록을 다시 덮지 않게)
        closed = true
        // 이 클라이언트가 바꾼 최근 목록이 아직 디스크에 없으면 그 자리에서 쓴다(바꾼 것이 없으면 아무것도 쓰지 않는다).
        // UI 스레드에서는 이미 예약된 비동기 쓰기에 맡긴다.
        if (!isMainThread()) safely(Unit) { persistRecent() }
        try {
            executor.shutdown()
            motionPool.shutdown()
        } catch (_: Throwable) {
        }
        try {
            val app = lifecycleApp
            val callbacks = lifecycleCallbacks
            if (app != null && callbacks != null) app.unregisterActivityLifecycleCallbacks(callbacks)
        } catch (_: Throwable) {
        }
        lifecycleApp = null
        lifecycleCallbacks = null
        try {
            if (parent == null) telemetry?.close() // a language view leaves the parent's sender running
        } catch (_: Throwable) {
        }
        listeners.clear()
        val derived = synchronized(langClientsLock) {
            val copy = langClients.values.toList()
            langClients.clear()
            copy
        }
        for (child in derived) {
            try {
                child.close()
            } catch (_: Throwable) {
            }
        }
    }

    // --- Public suspend APIs (zero coroutines-core dependency) ---

    /**
     * 스티커 하나. 기본은 정지 그림(original/thumb/플랫폼 프리셋)과 움직임 힌트 `motionAvailable`만 준다.
     * [motion] = [KwayriMotion.INCLUDE]일 때만 공식 움직임(`k-<id>`)을 files 끝에 preset "motion"으로 붙인다(ASSET.md §1).
     */
    suspend fun get(id: String, motion: String? = null): Asset? = runIo { getSync(id, includeKeywords = true, motion = motion) }

    suspend fun draw(id: String): Asset? = runIo { getSync(id, includeKeywords = false) }

    suspend fun search(query: String, options: SearchOptions = SearchOptions()): List<Asset> =
        runIo { searchSync(query, options) }

    suspend fun collections(): List<CollectionSummary> = runIo { collectionsSync() }

    /** 팩 하나. [motion]은 [get]과 같은 규칙(기본은 정지 그림만, [KwayriMotion.INCLUDE]일 때만 공식 움직임). */
    suspend fun collection(id: String, motion: String? = null): CollectionDetail? = runIo { collectionSync(id, motion) }

    suspend fun emotions(): List<EmotionChip> = runIo { emotionsSync() }

    suspend fun prefetch(ids: Collection<String>) = runIo { prefetchSync(ids) }

    suspend fun refresh(): Boolean = runIo { refreshSync() }

    suspend fun recentStickers(): List<Asset> = runIo { recentStickersSync() }

    /**
     * Returns published, non-withdrawn animation variants of [id] in best order (ASSET.md §6).
     * Pass [by] to restrict results to one creatorId. Never throws; returns empty list offline.
     */
    suspend fun variants(id: String, by: String? = null): List<Variant> =
        runIo { variantsSync(id, by) }

    /**
     * Returns one published, non-withdrawn variant by [variantId], or null if missing/withdrawn.
     */
    suspend fun variant(id: String, variantId: String): Variant? =
        runIo { variantSync(id, variantId) }

    /**
     * Picks the animation variant to send with a message (ASSET.md §6.1).
     *
     * Call once when sending (`animate = "best"` or `"random"`), and **store the returned
     * `variantId` in your message** (or `null` for the still picture) so every recipient renders
     * the same motion (`animate = message.variantId ?: "off"`) even if the top variant changes later.
     *
     * Never throws; returns `null` when `animate == "off"`, offline, or when no matching variant exists.
     */
    suspend fun resolveVariant(
        id: String,
        animate: String? = KwayriAnimate.BEST,
        previousVariantId: String? = null,
        by: String? = null,
        random: () -> Double = { Math.random() }
    ): String? = runIo {
        resolveVariantSync(id, animate, previousVariantId, by, random)
    }

    suspend fun loadMedia(url: String, allowAnimation: Boolean = true): DecodedStickerMedia? =
        runIo { loadMediaSync(url, allowAnimation) }

    // --- Async callback helpers for View / Java callers ---

    fun <T> executeAsync(block: () -> T, onResult: (Result<T>) -> Unit) {
        val task = Runnable {
            val res = try {
                Result.success(block())
            } catch (t: Throwable) {
                Result.failure(t)
            }
            try {
                onResult(res)
            } catch (_: Throwable) {
            }
        }
        try {
            executor.execute(task)
        } catch (_: Throwable) {
            Thread(task, "kwayri-io").apply { isDaemon = true }.start()
        }
    }

    // --- Synchronous core (run on a worker thread) ---

    /**
     * Asset A (pack detail) for [id] — B (thumbnail only) when the pack detail cannot be had right now.
     * [includeKeywords] = true (`get`) also uses the language file (keywords, pack name); false (`draw`) needs only
     * the base and the pack detail and never downloads a language file.
     * null for an unknown id. Throws `WITHDRAWN`, or `NETWORK` when nothing was ever downloaded and the network fails.
     */
    @JvmOverloads
    fun getSync(id: String, includeKeywords: Boolean = true, motion: String? = null): Asset? {
        if (id.isBlank()) return null
        return guarded(null) {
            beginUse()
            var b = currentBase() ?: throw networkError()
            if (withdrawnCache.isWithdrawn(id)) {
                throw KwayriException(KwayriErrorCode.WITHDRAWN, "[kwayri] sticker $id is no longer available")
            }
            var row = b.rowById[id]
            if (row == null && recheckForUnknownId()) {
                if (withdrawnCache.isWithdrawn(id)) {
                    throw KwayriException(KwayriErrorCode.WITHDRAWN, "[kwayri] sticker $id is no longer available")
                }
                b = currentBase() ?: b
                row = b.rowById[id]
            }
            if (withdrawnCache.isWithdrawn(id)) {
                throw KwayriException(KwayriErrorCode.WITHDRAWN, "[kwayri] sticker $id is no longer available")
            }
            if (row == null) return@guarded null
            val pack = b.packBySlug[row.slug]
            // draw: base + pack detail only (titles from the detail's labels). get: plus the language file.
            val lf = if (includeKeywords) currentLang() else null
            val detail = currentPack(row.slug, b)
            val sticker = detail?.sticker(id)
            if (sticker != null) {
                ToAsset.fromPackSticker(sticker, detail, pack, lf, filesOrigin(), site, localeChain, motion, motionOf(id, sticker.optInt("a", 0) == 1, motion))
            } else {
                ToAsset.fromBaseRow(row, pack, lf, filesOrigin(), site, motionOf(id, row.a, motion))
            }
        }
    }

    fun searchSync(query: String, options: SearchOptions = SearchOptions()): List<Asset> {
        return guarded(emptyList()) {
            beginUse()
            val b = currentBase() ?: throw networkError()
            val lf = currentLang()
            val ids = SearchEngine.search(
                ids = b.ids,
                query = query,
                emotionId = options.emotion,
                lang = lf,
                withdrawn = withdrawnCache,
                offset = options.offset,
                limit = options.limit
            )
            ids.mapNotNull { id -> b.rowById[id]?.let { ToAsset.fromBaseRow(it, b.packBySlug[it.slug], lf, filesOrigin(), site) } }
        }
    }

    fun collectionsSync(): List<CollectionSummary> {
        return guarded(emptyList()) {
            beginUse()
            val b = currentBase() ?: throw networkError()
            val lf = currentLang()
            val w = withdrawnCache
            b.packs.filter { it.slug !in w.packs }.map { summaryOf(it, lf) }
        }
    }

    @JvmOverloads
    fun collectionSync(id: String, motion: String? = null): CollectionDetail? {
        if (id.isBlank()) return null
        return guarded(null) {
            beginUse()
            val b = currentBase() ?: throw networkError()
            if (id in withdrawnCache.packs) return@guarded null
            val pack = b.packBySlug[id] ?: return@guarded null
            val lf = currentLang()
            val detail = currentPack(id, b)
            val w = withdrawnCache
            val stickers = ArrayList<Asset>()
            if (detail != null) {
                val live = ArrayList<JSONObject>()
                for (i in 0 until detail.stickers.length()) {
                    val s = detail.stickers.optJSONObject(i) ?: continue
                    val sid = s.optString("id", "")
                    if (sid.isEmpty() || w.isWithdrawn(sid, id)) continue
                    live.add(s)
                }
                val moving = motionsOf(live.filter { it.optInt("a", 0) == 1 }.map { it.optString("id", "") }, motion)
                for (s in live) {
                    stickers.add(ToAsset.fromPackSticker(s, detail, pack, lf, filesOrigin(), site, localeChain, motion, moving[s.optString("id", "")]))
                }
            } else {
                // Offline without this pack's detail: thumbnails from the base still fill the grid.
                val live = b.stickers.filter { it.slug == id && !w.isWithdrawn(it.id, id) }
                val moving = motionsOf(live.filter { it.a }.map { it.id }, motion)
                for (row in live) stickers.add(ToAsset.fromBaseRow(row, pack, lf, filesOrigin(), site, moving[row.id]))
            }
            CollectionDetail(summaryOf(pack, lf), stickers)
        }
    }

    fun emotionsSync(): List<EmotionChip> {
        return guarded(emptyList()) {
            beginUse()
            currentBase() ?: throw networkError()
            currentLang()?.chips?.map { EmotionChip(id = it.id, label = it.label) } ?: emptyList()
        }
    }

    fun prefetchSync(ids: Collection<String>) {
        for (id in ids.distinct()) {
            try {
                // Drawable Asset (no language file), then its thumbnail into the device cache (like JS prefetch).
                val asset = getSync(id, includeKeywords = false) ?: continue
                val file = asset.files.firstOrNull { it.preset == "thumb" } ?: ToAsset.pickFile(asset, animate = false)
                file?.let { loadMediaSync(it.url, allowAnimation = false) }
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * 움직임 opt-in(ASSET.md §1): [KwayriMotion.INCLUDE]이고 스티커에 a:1 표시가 있을 때만 변형 파일을 읽어
     * 공식 움직임(`k-<id>`, API가 붙이는 것과 같은 파일)의 motion을 돌려준다. 기본 경로는 변형 파일을 받지 않는다.
     * a 표시가 없으면 null — 옛 팩 상세에 남은 움직이는 파일은 ToAsset이 그대로 둔다.
     */
    private fun motionOf(stickerId: String, marked: Boolean, motion: String?): AssetFile? {
        if (!ToAsset.wantsMotion(motion) || !marked) return null
        return variantsSync(stickerId).firstOrNull { it.id == "k-$stickerId" }?.files?.motion
    }

    /**
     * 팩 한 번 열 때 a:1 스티커들의 공식 움직임을 동시 [MOTION_PARALLEL]개까지 나눠 읽는다(JS collection의 Promise.all과 같은 결과).
     * 콜드 캐시에서 매니페스트를 하나씩 기다리지 않게 한다. 기본(include 아님)은 아무것도 읽지 않는다.
     */
    private fun motionsOf(markedIds: List<String>, motion: String?): Map<String, AssetFile?> {
        if (!ToAsset.wantsMotion(motion) || markedIds.isEmpty()) return emptyMap()
        val ids = markedIds.distinct()
        val serial = { ids.associateWith { motionOf(it, true, motion) } }
        if (ids.size == 1 || motionPool.isShutdown) return serial()
        val jobs = try {
            ids.map { sid -> sid to motionPool.submit<AssetFile?> { motionOf(sid, true, motion) } }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return serial() // close() 뒤 호출도 답한다(close 계약)
        }
        return jobs.associate { (sid, job) -> sid to (try { job.get() } catch (_: Throwable) { null }) }
    }

    // --- Variants (ASSET.md §6, CACHE.md §10): immutable, hash-named files ---

    fun variantsSync(id: String, by: String? = null): List<Variant> {
        if (id.isBlank() || isWithdrawn(id)) return emptyList()
        return safely(emptyList()) {
            beginUse()
            val index = currentVariantIndex() ?: return@safely emptyList()
            val entry = index.optJSONObject("stickers")?.optJSONObject(id) ?: return@safely emptyList()
            val m = entry.optString("manifest", "").takeIf { HASH.matches(it) } ?: return@safely emptyList()
            val manifest = currentManifest(id, m) ?: return@safely emptyList()
            val arr = manifest.optJSONArray("variants") ?: return@safely emptyList()
            val parsed = ArrayList<Variant>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                try {
                    parsed.add(KwayriVariants.toVariant(obj, id, filesOrigin()))
                } catch (_: Throwable) {
                }
            }
            val w = withdrawnCache
            val byFilter = by?.takeIf { it.isNotEmpty() }
            parsed.sortedWith(KwayriVariants.bestOrder).filter { v ->
                v.id.isNotEmpty() && v.files.motion != null && !w.isVariantWithdrawn(v.id) &&
                    (byFilter == null || v.creatorId == byFilter)
            }
        }
    }

    fun variantSync(id: String, variantId: String): Variant? {
        if (id.isBlank() || variantId.isBlank() || withdrawnCache.isVariantWithdrawn(variantId)) return null
        return variantsSync(id).firstOrNull { it.id == variantId }
    }

    /**
     * Synchronous counterpart to [resolveVariant]. Store the returned `variantId` in the message
     * (`null` = still image). Never throws.
     */
    fun resolveVariantSync(
        id: String,
        animate: String? = KwayriAnimate.BEST,
        previousVariantId: String? = null,
        by: String? = null,
        random: () -> Double = { Math.random() }
    ): String? {
        if (id.isBlank() || KwayriVariants.isAnimateOff(animate)) return null
        return safely(null) {
            KwayriVariants.chooseVariant(
                variants = variantsSync(id),
                animate = animate,
                previousVariantId = previousVariantId,
                by = by,
                random = random
            )
        }
    }

    // --- Recent stickers (device-local, max 24, filtered by withdrawn) ---

    fun recentIds(): List<String> {
        return readRecentRaw().filter { !withdrawnCache.isWithdrawn(it) }
    }

    /**
     * Puts [id] first in the recent list. Safe on the UI thread: the disk write happens on a worker.
     * A language view records into its parent's list: the parent and every language view hear [KwayriChange.RECENT].
     */
    fun recordRecent(id: String) {
        parent?.let { return it.recordRecent(id) }
        if (id.isBlank() || withdrawnCache.isWithdrawn(id)) return
        val update = Runnable {
            safely(Unit) {
                updateRecent { before ->
                    listOf(id) + before.filter { it != id && !withdrawnCache.isWithdrawn(it) }.take(MAX_RECENT - 1)
                }
                executeAsync({ persistRecent() }) {}
                notifyRecent()
            }
        }
        if (recentMemory != null || !isMainThread()) update.run() else executeAsync({ update.run() }) {}
    }

    /** Recent stickers as list items (B, from the base); picking one resolves the full Asset with [getSync]. */
    fun recentStickersSync(): List<Asset> {
        return safely(emptyList()) {
            val ids = recentIds()
            if (ids.isEmpty()) return@safely emptyList()
            beginUse()
            val b = currentBase() ?: return@safely emptyList()
            val lf = currentLang()
            ids.mapNotNull { id -> b.rowById[id]?.let { ToAsset.fromBaseRow(it, b.packBySlug[it.slug], lf, filesOrigin(), site) } }
        }
    }

    // 최근 목록의 원본은 메모리(recentMemory)다. 바꾸기는 recentLock 안에서 읽고-바꾸고-넣기를 한 번에 하고,
    // 디스크 쓰기(persistRecent)는 쓸 때의 최신 메모리를 쓴다 — 늦게 도는 쓰기가 새 목록을 옛 값으로 덮지 않는다.
    // recentDirty: 이 클라이언트가 바꿨는데 아직 디스크에 쓰지 않은 것이 있다. 바꾼 적 없는 클라이언트는 디스크를 건드리지 않는다
    // (같은 저장소를 쓰는 다른·새 클라이언트가 쓴 목록을 읽기만 한 옛 메모리로 덮지 않게).
    @Volatile
    private var recentMemory: List<String>? = null

    @Volatile
    private var recentDirty = false
    private val recentLock = Any()
    private val recentWriteLock = Any()

    /** The recent list changed: this client's subscribers and those of every language view made from it. */
    private fun notifyRecent() {
        notifySubscribers(KwayriChange.RECENT)
        for (view in synchronized(langClientsLock) { langClients.values.toList() }) view.notifySubscribers(KwayriChange.RECENT)
    }

    // One list per device: a language view reads and writes its parent's.
    private fun readRecentRaw(): List<String> {
        parent?.let { return it.readRecentRaw() }
        recentMemory?.let { return it }
        if (isMainThread()) return emptyList()
        synchronized(recentLock) {
            recentMemory?.let { return it }
            val fromDisk = try {
                storage?.get(KEY_RECENT)?.let { text -> ToAsset.jsonArrayToStrings(JSONObject(text).optJSONArray("data")) }
            } catch (_: Throwable) {
                null
            } ?: emptyList()
            recentMemory = fromDisk
            return fromDisk
        }
    }

    /** 메모리 목록을 [change]로 바꾼다(읽기·바꾸기·넣기를 한 잠금 안에서). 바뀌었으면 true. */
    private fun updateRecent(change: (List<String>) -> List<String>): Boolean {
        parent?.let { return it.updateRecent(change) }
        synchronized(recentLock) {
            val before = readRecentRaw()
            val after = change(before)
            if (after == before) return false
            recentMemory = after
            recentDirty = true
            return true
        }
    }

    /** 바꾼 것이 있을 때만 지금의 메모리 목록을 디스크에 쓴다(쓰기끼리는 차례로 — 마지막 쓰기가 최신 목록이다). */
    private fun persistRecent() {
        parent?.let { return it.persistRecent() }
        synchronized(recentWriteLock) {
            if (!recentDirty) return
            recentDirty = false
            val ids = recentMemory ?: return
            val arr = JSONArray()
            ids.forEach { arr.put(it) }
            // 쓰기가 실패하면 바뀐 것이 남은 채로 둔다 — 다음 기록·닫기에서 다시 쓴다.
            if (!writeEnvelope(KEY_RECENT, null, arr.toString())) recentDirty = true
        }
    }

    // --- Media cache (memory LRU + disk LRU 64MB) ---

    /** Memory first; the disk cache only off the UI thread (on the UI thread a miss returns null and [loadMediaSync] reads the disk). */
    fun getCachedMediaSync(url: String, allowAnimation: Boolean = true): DecodedStickerMedia? {
        return try {
            val memKey = mediaMemKey(url, allowAnimation)
            memoryMedia.get(memKey)?.let { return it }
            if (isMainThread()) return null
            val diskBytes = diskMedia?.get(url) ?: return null
            val decoded = MediaDecoder.decode(diskBytes, allowAnimation) ?: return null
            memoryMedia.put(memKey, decoded)
            decoded
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Downloads and decodes one image. Images are immutable (content-hashed names) and never re-checked.
     * A 429 from the edge pauses image requests to this origin for its Retry-After and returns null (an empty slot);
     * other failures throw `NETWORK` so views can report them.
     */
    fun loadMediaSync(url: String, allowAnimation: Boolean = true): DecodedStickerMedia? {
        getCachedMediaSync(url, allowAnimation)?.let { return it }
        if (mediaPaused(clock())) return null
        val memKey = mediaMemKey(url, allowAnimation)
        val result = dedupe("media:$memKey") {
            try {
                val resp = transport.get(url, emptyMap(), dataTimeoutMs)
                when {
                    resp.statusCode == 429 -> {
                        mediaPauseMs = retryAfterMs(resp.headers) ?: DEFAULT_MEDIA_PAUSE_MS
                        mediaPausedAt = clock()
                        MediaOutcome(null, null)
                    }
                    resp.statusCode !in 200..299 || resp.body.isEmpty() ->
                        MediaOutcome(null, KwayriException(KwayriErrorCode.NETWORK, "HTTP ${resp.statusCode} loading media $url"))
                    else -> {
                        diskMedia?.put(url, resp.body)
                        val decoded = MediaDecoder.decode(resp.body, allowAnimation)
                        if (decoded != null) memoryMedia.put(memKey, decoded)
                        MediaOutcome(decoded, null)
                    }
                }
            } catch (e: KwayriException) {
                MediaOutcome(null, e)
            } catch (t: Throwable) {
                MediaOutcome(null, KwayriException(KwayriErrorCode.NETWORK, "Failed loading media $url", cause = t))
            }
        }
        result?.error?.let { throw it }
        return result?.media
    }

    private class MediaOutcome(val media: DecodedStickerMedia?, val error: KwayriException?)

    private fun mediaPaused(now: Long): Boolean {
        val at = mediaPausedAt
        if (at == 0L) return false
        val elapsed = now - at
        return elapsed in 0 until mediaPauseMs
    }

    private fun mediaMemKey(url: String, allowAnimation: Boolean): String =
        if (allowAnimation) "a:$url" else "s:$url"

    // --- Catalog check (CACHE.md §3) ---

    /** Starts a check in the background when the last one is older than the refresh interval (and not waiting after a failure). */
    fun triggerBackgroundRefresh() {
        if (closed) return
        try {
            executor.execute {
                safely(Unit) {
                    ensureLoaded()
                    if (shouldCheck(clock())) runCheck()
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * Checks the catalog now, clearing automatic retry cooldowns (root + failed files), while respecting any
     * active 429 Retry-After window. `true` when new data was swapped in. Never throws.
     */
    fun refreshSync(): Boolean {
        return safely(false) {
            ensureLoaded()
            val now = clock()
            val blocked = synchronized(lock) {
                if (isRateLimited(now)) {
                    true
                } else {
                    failAt = 0L
                    failWaitMs = 0L
                    fileFailUntil.clear()
                    false
                }
            }
            if (blocked) return@safely false
            runCheck()
        }
    }

    private fun beginUse() {
        if (appId == null) {
            if (!isDevMode) {
                throw KwayriException(
                    KwayriErrorCode.APP_ID_REQUIRED,
                    "[kwayri] appId is required in release builds. Register at $CONSOLE_URL"
                )
            }
            if (!warnedDevNoAppId) {
                warnedDevNoAppId = true
                logger("[kwayri] dev mode (no appId). Register at $CONSOLE_URL before release.")
            }
        }
        ensureLoaded()
        usedData = true
        val (hasRoot, curAuthErr) = synchronized(lock) { (root != null) to authErrorCode }
        if (!hasRoot || curAuthErr != null) {
            // First need on a fresh install or auth error recovery: fetch now unless waiting on backoff.
            if (shouldCheck(clock())) runCheck()
        } else {
            ensureWithdrawn()
            if (!closed && shouldCheck(clock())) triggerBackgroundRefresh()
        }
        authErrorCode?.let { code ->
            throw KwayriException(code, "[kwayri] app registration rejected ($code). Check $CONSOLE_URL")
        }
    }

    private fun shouldCheck(now: Long): Boolean {
        synchronized(lock) {
            // No root yet or auth error: try on every use, but never again before the next-try time of the last failure.
            if (root == null || authErrorCode != null) return !waitingAfterFailure(now)
            val age = now - checkedAt
            val stale = checkedAt == 0L || age < 0L || age >= refreshEveryMs
            if (!stale) return false
            return !waitingAfterFailure(now)
        }
    }

    private fun isRateLimited(now: Long): Boolean {
        val at = rateLimitedAt
        if (at == 0L) return false
        val since = now - at
        return since in 0 until rateLimitWaitMs
    }

    private fun waitingAfterFailure(now: Long): Boolean {
        if (isRateLimited(now)) return true
        if (failAt == 0L) return false
        val since = now - failAt
        return since in 0 until failWaitMs
    }

    /** An id the base does not know (a newer pack from another device): re-check, at most once per 10 minutes. */
    private fun recheckForUnknownId(): Boolean {
        val now = clock()
        val due = synchronized(lock) {
            val age = now - checkedAt
            (age < 0L || age >= UNKNOWN_ID_RECHECK_MS) && !waitingAfterFailure(now)
        }
        if (!due) return false
        runCheck()
        return true
    }

    /** One check at a time; callers arriving meanwhile wait for its result. */
    private fun runCheck(): Boolean = dedupe("check") { performCheck() } ?: false

    private fun performCheck(): Boolean {
        val now = clock()
        val (current, etag) = synchronized(lock) { root to rootEtag }
        val headers = if (current != null && !etag.isNullOrBlank()) mapOf("If-None-Match" to etag) else emptyMap()
        val resp = try {
            transport.get("$origin/$rootRequestPath", headers, rootTimeoutMs)
        } catch (_: Throwable) {
            return failed(now, HOUR_MS)
        }
        if (resp.statusCode == 403) {
            val code = parseAppGateError(resp.body)
            synchronized(lock) { authErrorCode = code }
            return failed(now, HOUR_MS)
        }
        if (resp.statusCode == 304 && current != null) {
            synchronized(lock) { authErrorCode = null }
            markChecked(now)
            // 304 but a file this root needs is not on the device: fetch just that file.
            currentBase()
            if (holdsLanguageFile()) currentLang()
            ensureWithdrawn()
            return false
        }
        if (resp.statusCode == 429) return failed(now, retryAfterMs(resp.headers) ?: HOUR_MS, retryAfter = true)
        if (resp.statusCode !in 200..299) return failed(now, HOUR_MS)
        val json = try {
            JSONObject(String(resp.body, Charsets.UTF_8))
        } catch (_: Throwable) {
            return failed(now, HOUR_MS)
        }
        val v = json.optInt("v", -1)
        if (v != RootDoc.VERSION) {
            val warn = synchronized(lock) { (!warnedVersion).also { warnedVersion = true } }
            // This address only ever serves format 2 (a newer format has its own root path): a bad deploy, not an old SDK.
            if (warn) logger("[kwayri] ${RootDoc.PATH} v=$v is not delivery format ${RootDoc.VERSION}; keeping cached stickers until the root is fixed")
            // Not a failure loop: the next check follows the normal interval (fixing the deploy recovers by itself).
            if (current != null) {
                markChecked(now)
                return false
            }
            return failed(now, HOUR_MS)
        }
        val next = RootDoc.parse(json) ?: return failed(now, HOUR_MS)
        return swapTo(next, resp.headers["etag"], now)
    }

    /** Records a failed check: next try in an hour (10 s while no root was ever had), or the server's Retry-After. */
    private fun failed(now: Long, waitMs: Long, retryAfter: Boolean = false): Boolean {
        synchronized(lock) {
            val wait = if (root == null && !retryAfter) FIRST_RUN_RETRY_MS else waitMs
            val clamped = wait.coerceIn(0L, MAX_WAIT_MS)
            failAt = now
            failWaitMs = clamped
            if (retryAfter) {
                rateLimitedAt = now
                rateLimitWaitMs = clamped
            }
        }
        return false
    }

    private fun markChecked(now: Long) {
        val (r, etag, canWrite) = synchronized(lock) {
            checkedAt = now
            authErrorCode = null
            failAt = 0L
            failWaitMs = 0L
            rateLimitedAt = 0L
            rateLimitWaitMs = 0L
            Triple(root, rootEtag, diskRootSynced)
        }
        if (r != null && canWrite) writeRoot(r, etag, now)
    }

    /**
     * Swap in a new root as one unit (CACHE.md §3 item 4): every changed child file in use is downloaded and checked
     * first; only when all succeed are they stored, and the root (+ETag, check time) is stored last.
     * Any failure keeps the old root and files; the next try sees the old ETag and gets a 200 again.
     */
    private fun swapTo(next: RootDoc, etag: String?, now: Long): Boolean {
        clearPending()
        val prev = synchronized(lock) { root }
        val heldLang = synchronized(lock) { langFile }
        val prevBase = synchronized(lock) { base } ?: readBaseStored()

        val needDiskSync = storage != null && synchronized(lock) { !diskRootSynced }

        // base
        val cachedBase = if (needDiskSync) readBaseStored()?.takeIf { it.hash == next.base } else loadBaseStored(next.base)
        val newBase = cachedBase ?: when (val got = fetchData("b.${next.base}.json", next.base, from = next.files ?: origin) { BaseFile.parse(it, next.base) != null }) {
            is Fetched.Ok -> BaseFile.parse(got.json, next.base)?.also { pendingWrite(KEY_BASE, next.base, got.text, required = true) }
            else -> null
        } ?: return failed(now, HOUR_MS)

        // language file (the one this client uses under the new root)
        val wantLang = LocaleChain.pickLanguage(requestedTags(), next.langs.keys)
        // The language file only on devices that hold one (search, picker, get) — a device that only draws never
        // downloads it (CACHE.md §3 item 4). A language that fails while we hold an older copy of it keeps the whole
        // last good set (retry later) rather than switching the app to another language; only a device without that
        // language moves down the chain.
        val holdsLang = heldLang != null || heldLangCodes(prev, next).isNotEmpty()
        val langChain = if (holdsLang) LocaleChain.languageChain(wantLang, next.langs.keys).filter { it in next.langs } else emptyList()
        var newLang: LangFile? = null
        for (code in langChain) {
            val h = next.langs.getValue(code)
            val cachedLang = if (needDiskSync) readLangStored(code)?.takeIf { it.hash == h } else loadLangStored(code, h)
            newLang = cachedLang
                ?: (fetchData(langPath(code, h), h, from = next.files ?: origin) { LangFile.parse(it, h, code) != null } as? Fetched.Ok)
                    ?.let { got -> LangFile.parse(got.json, h, code)?.also { pendingWrite(langKey(code), h, got.text, required = true) } }
            if (newLang != null) break
            if (readLangStored(code) != null) return failed(now, HOUR_MS).also { clearPending() }
        }
        if (langChain.isNotEmpty() && newLang == null) return failed(now, HOUR_MS).also { clearPending() }

        // pack details this device holds
        val held = HashSet<String>()
        synchronized(lock) { held.addAll(packs.keys) }
        prevBase?.packs?.forEach { p -> if (readStoredHash(packKey(p.slug)) != null) held.add(p.slug) }
        val newPacks = HashMap<String, PackDetail>()
        val dropPacks = HashSet<String>()
        for (slug in held) {
            val h = newBase.packBySlug[slug]?.detail
            if (h == null) {
                dropPacks.add(slug)
                continue
            }
            val have = synchronized(lock) { packs[slug] }?.takeIf { it.hash == h } ?: loadPackStored(slug, h)
            if (have != null) {
                newPacks[slug] = have
                continue
            }
            // A pack detail may fail alone: the last good copy keeps answering and the next use retries it.
            val got = fetchData(packPath(slug, h), h, from = next.files ?: origin) { PackDetail.parse(it, h, slug) != null }
            (got as? Fetched.Ok)?.let { PackDetail.parse(it.json, h, slug)?.also { _ -> pendingWrite(packKey(slug), h, it.text, required = false) } }
                ?.let { newPacks[slug] = it }
        }

        // withdrawn list
        var newWithdrawn: Pair<String, SearchEngine.WithdrawnSet>? = null
        val curWithdrawnHash = if (needDiskSync) readStoredHash(KEY_WITHDRAWN) else synchronized(lock) { withdrawnHash }
        if (next.withdrawn != null && next.withdrawn != curWithdrawnHash) {
            val got = fetchData("withdrawn.json?v=${LocaleChain.encodeUriComponent(next.withdrawn)}", next.withdrawn, from = next.files ?: origin) { true }
            val ok = got as? Fetched.Ok ?: return failed(now, HOUR_MS).also { clearPending() }
            newWithdrawn = next.withdrawn to parseWithdrawn(ok.json)
            pendingWrite(KEY_WITHDRAWN, next.withdrawn, ok.text, required = true)
        }

        // variants (only when this device already holds the index)
        val heldIndex = synchronized(lock) { variantIndex } ?: readVariantIndexStored()
        var newIndex: Pair<String, JSONObject>? = heldIndex
        val newManifests = HashMap<String, Pair<String, JSONObject>>()
        val dropManifests = HashSet<String>()
        var dropAllVariants = false
        if (heldIndex != null) {
            val heldIds = HashSet<String>()
            synchronized(lock) { heldIds.addAll(manifests.keys) }
            heldIndex.second.optJSONObject("stickers")?.keys()?.forEach { sid ->
                if (readStoredHash(variantKey(sid)) != null) heldIds.add(sid)
            }
            val vh = next.variants
            if (vh == null) {
                dropAllVariants = true
                dropManifests.addAll(heldIds)
                newIndex = null
            } else if (vh != heldIndex.first) {
                // Variants may fail alone (the held index keeps answering; the next use fetches the new one).
                val got = fetchData("variants/index.$vh.json", vh, from = next.files ?: origin) { it.optJSONObject("stickers") != null }
                val ok = got as? Fetched.Ok
                if (ok != null) {
                newIndex = vh to ok.json
                pendingWrite(KEY_VARIANTS, vh, ok.text, required = false)
                val stickersObj = ok.json.optJSONObject("stickers")
                for (sid in heldIds) {
                    val m = stickersObj?.optJSONObject(sid)?.optString("manifest", "")?.takeIf { HASH.matches(it) }
                    if (m == null) {
                        dropManifests.add(sid)
                        continue
                    }
                    val have = synchronized(lock) { manifests[sid] }?.takeIf { it.first == m } ?: loadManifestStored(sid, m)
                    if (have != null) {
                        newManifests[sid] = have
                        continue
                    }
                    val gm = fetchData(manifestPath(sid, m), m, from = next.files ?: origin) { it.optJSONArray("variants") != null }
                    val okm = gm as? Fetched.Ok ?: continue
                    newManifests[sid] = m to okm.json
                    pendingWrite(variantKey(sid), m, okm.text, required = false)
                }
                }
            }
        }

        // Everything downloaded and checked: store the children, then the root last.
        val changed = prev == null ||
            prev.base != next.base ||
            (newLang != null && (heldLang?.lang != newLang.lang || heldLang.hash != newLang.hash)) ||
            prev.withdrawn != next.withdrawn ||
            prev.variants != next.variants
        // Withdrawn clean-up first, while the pack details and both bases still name the pictures to remove.
        newWithdrawn?.let { (h, set) -> applyWithdrawn(h, set, newBase) }
        val requiredStored = flushPending()
        if (requiredStored) {
            for (slug in dropPacks) deleteEnvelope(packKey(slug))
            for (sid in dropManifests) deleteEnvelope(variantKey(sid))
            if (dropAllVariants) deleteEnvelope(KEY_VARIANTS)
        }
        synchronized(lock) {
            root = next
            if (requiredStored) rootEtag = etag
            checkedAt = now
            authErrorCode = null
            failAt = 0L
            failWaitMs = 0L
            rateLimitedAt = 0L
            rateLimitWaitMs = 0L
            diskRootSynced = requiredStored
            base = newBase
            if (newLang != null) langFile = newLang
            for (slug in dropPacks) packs.remove(slug)
            packs.putAll(newPacks)
            variantIndex = newIndex
            for (sid in dropManifests) manifests.remove(sid)
            manifests.putAll(newManifests)
            fileFailUntil.clear()
        }
        // The language actually in use (a broken preferred file is not re-requested every minute).
        lang = newLang?.lang ?: wantLang
        if (newLang != null && requiredStored) {
            // Language files this device no longer uses (another language, or one the root dropped) leave the device.
            val keepLangs = if (isDerivedLangClient) {
                next.langs.keys + newLang.lang
            } else {
                synchronized(langClientsLock) { langClients.keys.toSet() } + newLang.lang
            }
            val gone = (prev?.langs?.keys.orEmpty() + next.langs.keys + LocaleChain.SUPPORTED_LOCALES).toSet() - keepLangs
            for (code in gone) deleteEnvelope(langKey(code))
        }
        if (requiredStored) {
            writeRoot(next, etag, now)
        }
        if (changed) notifySubscribers(KwayriChange.UPDATE)
        return changed
    }

    // Child files of a swap are written together, right before the root.
    private data class PendingWrite(
        val key: String,
        val hash: String?,
        val raw: String,
        val required: Boolean
    )

    private val pending = ThreadLocal<MutableList<PendingWrite>>()

    private fun pendingWrite(key: String, hash: String?, raw: String, required: Boolean) {
        val list = pending.get() ?: ArrayList<PendingWrite>().also { pending.set(it) }
        list.add(PendingWrite(key, hash, raw, required))
    }

    private fun clearPending() = pending.remove()

    /**
     * Persists all staged child files. Returns `false` if any required child write failed so the caller skips
     * deleting old language files and skips updating the stored root/ETag (CACHE.md §3.4).
     */
    private fun flushPending(): Boolean {
        val list = pending.get() ?: return true
        pending.remove()
        if (storage == null) return true
        var allRequiredOk = true
        for (item in list) {
            val ok = writeEnvelope(item.key, item.hash, item.raw)
            if (item.required && !ok) allRequiredOk = false
        }
        return allRequiredOk
    }

    /** Device (or app) language changed: keep the base, swap only the language file, tell subscribers. */
    private val relocalizeLock = Any()

    private fun relocalize() = synchronized(relocalizeLock) { relocalizeLocked() }

    private fun relocalizeLocked() {
        val next = LocaleChain.pickLanguage(requestedTags(), langList())
        if (next == lang) return
        lang = next
        val before = synchronized(lock) { langFile }?.lang
        // Only a device that uses language files gets the new one (a draw-only device keeps using labels).
        if (synchronized(lock) { root != null } && holdsLanguageFile()) currentLang()
        val now = synchronized(lock) { langFile }?.lang
        val keepOld = isDerivedLangClient || (before != null && synchronized(langClientsLock) { before in langClients })
        if (before != null && now != null && now != before) {
            if (!keepOld) deleteEnvelope(langKey(before)) // the old language leaves the device once the new one is in use
        } else {
            notifySubscribers(KwayriChange.UPDATE) // currentLang() notified when it switched files; the client language changed either way
        }
    }

    private fun requestedTags(): List<String> {
        val forced = langOverride
        if (forced != null) return listOf(forced)
        return try {
            deviceTags()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    /**
     * Where data files (all but the root) and images live: the root's `files` (https) when it names one, else the
     * client origin. Cache keys stay on the client origin.
     */
    private fun filesOrigin(r: RootDoc? = synchronized(lock) { root }): String = r?.files ?: origin

    /** True when this device uses language files (one in memory or stored) — draw-only devices never get one. */
    private fun holdsLanguageFile(): Boolean {
        if (synchronized(lock) { langFile } != null) return true
        val r = synchronized(lock) { root }
        return (r?.langs?.keys.orEmpty() + LocaleChain.SUPPORTED_LOCALES).distinct()
            .any { try { storage?.get(langKey(it)) != null } catch (_: Throwable) { false } }
    }

    /**
     * The withdrawn list the root names (bytes checked against its hash, like every hashed file). Also repairs a
     * stored list that does not match the root (an earlier write failed) without waiting for a new root.
     */
    private fun ensureWithdrawn() {
        val r = synchronized(lock) { root } ?: return
        val h = r.withdrawn ?: return
        if (synchronized(lock) { withdrawnHash } == h || inFileBackoff(KEY_WITHDRAWN)) return
        val got = dedupe("withdrawn:$h") {
            fetchData("withdrawn.json?v=${LocaleChain.encodeUriComponent(h)}", h, from = filesOrigin(r)) { true } as? Fetched.Ok
        }
        if (got == null) {
            setFileBackoff(KEY_WITHDRAWN)
            return
        }
        if (synchronized(lock) { root }?.withdrawn != h) return
        writeEnvelope(KEY_WITHDRAWN, h, got.text)
        applyWithdrawn(h, parseWithdrawn(got.json))
        notifySubscribers(KwayriChange.UPDATE)
    }

    /** Language codes this device holds a stored language file for. */
    private fun heldLangCodes(prev: RootDoc?, next: RootDoc): List<String> =
        (prev?.langs?.keys.orEmpty() + next.langs.keys + LocaleChain.SUPPORTED_LOCALES).distinct()
            .filter { try { storage?.get(langKey(it)) != null } catch (_: Throwable) { false } }

    private fun langList(): Collection<String> = synchronized(lock) { root?.langs?.keys } ?: LocaleChain.SUPPORTED_LOCALES

    // --- Files in use: memory → storage (same hash) → download → last good copy ---

    private fun currentBase(): BaseFile? {
        val r = synchronized(lock) { root }
        synchronized(lock) { base }?.let { if (r == null || it.hash == r.base) return it }
        if (r == null) return readBaseStored()?.also { b -> synchronized(lock) { if (base == null) base = b } }
        loadBaseStored(r.base)?.let { b ->
            synchronized(lock) { if (root?.base == b.hash) base = b }
            return b
        }
        val fetched = dedupe("base:${r.base}") {
            when (val got = fetchData("b.${r.base}.json", r.base) { BaseFile.parse(it, r.base) != null }) {
                is Fetched.Ok -> BaseFile.parse(got.json, r.base)?.also { writeEnvelope(KEY_BASE, r.base, got.text) }
                else -> null
            }
        }
        if (fetched != null) {
            synchronized(lock) { if (root?.base == fetched.hash) base = fetched }
            return fetched
        }
        return synchronized(lock) { base } ?: readBaseStored()?.also { b -> synchronized(lock) { if (base == null) base = b } }
    }

    /**
     * The language file for the client language (CACHE.md §3.1): the chain's first language the root lists.
     * On failure: the same language held (older) → another chain language held → download the next chain language
     * → null (titles = id, no search results; drawing still works).
     */
    private fun currentLang(): LangFile? {
        val r = synchronized(lock) { root }
        val list = r?.langs?.keys ?: LocaleChain.SUPPORTED_LOCALES
        val chain = LocaleChain.languageChain(lang, list).filter { r == null || it in r.langs }
        if (chain.isEmpty()) return synchronized(lock) { langFile }
        val want = chain.first()
        val held = synchronized(lock) { langFile }
        val wantHash = r?.langs?.get(want)
        if (held != null && held.lang == want && (wantHash == null || held.hash == wantHash)) return held

        if (wantHash != null) {
            loadLangStored(want, wantHash)?.let { return useLang(it, held) }
            when (val got = fetchLangOnce(want, wantHash)) {
                is LangFetch.Ok -> return useLang(got.file, held)
                is LangFetch.Network -> return fallbackLang(chain, held, allowDownload = false)
                else -> {}
            }
        }
        return fallbackLang(chain, held, allowDownload = true)
    }

    private fun fallbackLang(chain: List<String>, held: LangFile?, allowDownload: Boolean): LangFile? {
        val want = chain.first()
        if (held != null && held.lang == want) return held
        readLangStored(want)?.let { return useLang(it, held) }
        for (code in chain.drop(1)) {
            if (held != null && held.lang == code) return held
            readLangStored(code)?.let { return useLang(it, held) }
        }
        if (allowDownload) {
            val r = synchronized(lock) { root }
            for (code in chain.drop(1)) {
                val h = r?.langs?.get(code) ?: continue
                when (val got = fetchLangOnce(code, h)) {
                    is LangFetch.Ok -> return useLang(got.file, held)
                    is LangFetch.Network -> break
                    else -> continue
                }
            }
        }
        if (held != null) return held
        // Nothing of the chain can be had (e.g. offline right after a language change): any language file this
        // device holds keeps chips, search and titles working until the new one arrives.
        val r = synchronized(lock) { root }
        for (code in (r?.langs?.keys.orEmpty() + LocaleChain.SUPPORTED_LOCALES).distinct()) {
            readLangStored(code)?.let { return useLang(it, null) }
        }
        return null
    }

    private fun useLang(file: LangFile, held: LangFile?): LangFile {
        synchronized(lock) { langFile = file }
        if (held != null && held.lang != file.lang) notifySubscribers(KwayriChange.UPDATE)
        return file
    }

    private sealed class LangFetch {
        class Ok(val file: LangFile) : LangFetch()
        object Network : LangFetch()
        object Missing : LangFetch()
    }

    private fun fetchLangOnce(code: String, hash: String): LangFetch {
        val key = langKey(code)
        if (inFileBackoff(key)) return LangFetch.Network
        val result = dedupe("lang:$code:$hash") {
            when (val got = fetchData(langPath(code, hash), hash) { LangFile.parse(it, hash, code) != null }) {
                is Fetched.Ok -> {
                    val file = LangFile.parse(got.json, hash, code)
                    if (file != null) writeEnvelope(key, hash, got.text)
                    if (file != null) LangFetch.Ok(file) else LangFetch.Missing
                }
                is Fetched.Network -> LangFetch.Network
                else -> LangFetch.Missing
            }
        } ?: LangFetch.Network
        if (result !is LangFetch.Ok) setFileBackoff(key)
        return result
    }

    private fun currentPack(slug: String, b: BaseFile): PackDetail? {
        val h = b.packBySlug[slug]?.detail ?: return null
        synchronized(lock) { packs[slug] }?.let { if (it.hash == h) return it }
        loadPackStored(slug, h)?.let { p ->
            synchronized(lock) { packs[slug] = p }
            return p
        }
        val key = packKey(slug)
        if (!inFileBackoff(key)) {
            val fetched = dedupe("pack:$slug:$h") {
                when (val got = fetchData(packPath(slug, h), h) { PackDetail.parse(it, h, slug) != null }) {
                    is Fetched.Ok -> PackDetail.parse(got.json, h, slug)?.also { writeEnvelope(key, h, got.text) }
                    else -> null
                }
            }
            if (fetched != null) {
                synchronized(lock) { packs[slug] = fetched }
                return fetched
            }
            setFileBackoff(key)
        }
        return synchronized(lock) { packs[slug] } ?: readPackStored(slug)?.also { p -> synchronized(lock) { packs[slug] = p } }
    }

    private fun currentVariantIndex(): JSONObject? {
        val r = synchronized(lock) { root }
        val held = synchronized(lock) { variantIndex }
        if (r == null) return (held ?: readVariantIndexStored()?.also { v -> synchronized(lock) { variantIndex = v } })?.second
        val h = r.variants ?: return null
        if (held != null && held.first == h) return held.second
        readVariantIndexStored()?.takeIf { it.first == h }?.let { v ->
            synchronized(lock) { variantIndex = v }
            return v.second
        }
        if (!inFileBackoff(KEY_VARIANTS)) {
            val fetched = dedupe("variants:$h") {
                when (val got = fetchData("variants/index.$h.json", h) { it.optJSONObject("stickers") != null }) {
                    is Fetched.Ok -> (h to got.json).also { writeEnvelope(KEY_VARIANTS, h, got.text) }
                    else -> null
                }
            }
            if (fetched != null) {
                synchronized(lock) { variantIndex = fetched }
                return fetched.second
            }
            setFileBackoff(KEY_VARIANTS)
        }
        return (held ?: readVariantIndexStored())?.second
    }

    private fun currentManifest(stickerId: String, m: String): JSONObject? {
        synchronized(lock) { manifests[stickerId] }?.let { if (it.first == m) return it.second }
        loadManifestStored(stickerId, m)?.let { v ->
            synchronized(lock) { manifests[stickerId] = v }
            return v.second
        }
        val key = variantKey(stickerId)
        if (!inFileBackoff(key)) {
            val fetched = dedupe("manifest:$stickerId:$m") {
                when (val got = fetchData(manifestPath(stickerId, m), m) { it.optJSONArray("variants") != null }) {
                    is Fetched.Ok -> (m to got.json).also { writeEnvelope(key, m, got.text) }
                    else -> null
                }
            }
            if (fetched != null) {
                synchronized(lock) { manifests[stickerId] = fetched }
                return fetched.second
            }
            setFileBackoff(key)
        }
        return (synchronized(lock) { manifests[stickerId] } ?: readEnvelopeData(key)?.let { (h, d) -> (h ?: "") to d })?.second
    }

    private fun inFileBackoff(key: String): Boolean {
        val now = clock()
        val until = synchronized(lock) { fileFailUntil[key] } ?: return false
        return now in (until - FILE_BACKOFF_MS) until until
    }

    private fun setFileBackoff(key: String) {
        val now = clock()
        synchronized(lock) { fileFailUntil[key] = now + FILE_BACKOFF_MS }
    }

    // --- Downloads ---

    private sealed class Fetched {
        class Ok(val text: String, val json: JSONObject) : Fetched()
        object Network : Fetched()
        object Missing : Fetched()
        object Bad : Fetched()
    }

    /**
     * GET `<origin>/data/<path>`; the body must hash to [hash] (first 16 hex of SHA-256) when given and pass [accept].
     * Network errors, time-outs, 5xx and 429 → Network; other statuses → Missing; wrong bytes or shape → Bad.
     */
    private fun fetchData(path: String, hash: String?, from: String = filesOrigin(), accept: (JSONObject) -> Boolean): Fetched {
        val resp = try {
            transport.get("$from/data/$path", emptyMap(), dataTimeoutMs)
        } catch (_: Throwable) {
            return Fetched.Network
        }
        if (resp.statusCode == 429 || resp.statusCode >= 500) return Fetched.Network
        if (resp.statusCode !in 200..299) return Fetched.Missing
        if (hash != null && sha16(resp.body) != hash) return Fetched.Bad
        return try {
            val text = String(resp.body, Charsets.UTF_8)
            val json = JSONObject(text)
            if (accept(json)) Fetched.Ok(text, json) else Fetched.Bad
        } catch (_: Throwable) {
            Fetched.Bad
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> dedupe(key: String, block: () -> T): T? {
        var owner = false
        val flight = synchronized(flightLock) {
            flights[key] ?: InFlight<Any?>().also {
                flights[key] = it
                owner = true
            }
        }
        if (!owner) return flight.await() as T?
        var value: T? = null
        try {
            value = block()
        } catch (_: Throwable) {
        } finally {
            synchronized(flightLock) { flights.remove(key) }
            flight.complete(value)
        }
        return value
    }

    // --- Withdrawn (CACHE.md §4) ---

    private fun parseWithdrawn(doc: JSONObject): SearchEngine.WithdrawnSet {
        return SearchEngine.WithdrawnSet(
            stickers = ToAsset.jsonArrayToStrings(doc.optJSONArray("stickers")).toHashSet(),
            packs = ToAsset.jsonArrayToStrings(doc.optJSONArray("packs")).toHashSet(),
            variants = ToAsset.jsonArrayToStrings(doc.optJSONArray("variants")).toHashSet()
        )
    }

    private fun applyWithdrawn(hash: String, set: SearchEngine.WithdrawnSet, nextBase: BaseFile? = null) {
        val before = withdrawnCache
        synchronized(lock) { withdrawnHash = hash }
        withdrawnCache = set
        val urls = HashSet<String>()
        val bases = listOfNotNull(synchronized(lock) { base }, nextBase).distinct()
        for (slug in set.packs) {
            if (slug in before.packs) continue
            for (b in bases) {
                b.packBySlug[slug]?.cover?.let { MediaCode.mediaUrl(it, slug, filesOrigin())?.let(urls::add) }
                b.stickers.forEach { row -> if (row.slug == slug) collectStickerUrls(row, urls) }
            }
            synchronized(lock) { packs.remove(slug) }
            deleteEnvelope(packKey(slug))
        }
        for (id in set.stickers) {
            if (id in before.stickers) continue
            val row = bases.firstNotNullOfOrNull { it.rowById[id] } ?: BaseRow(id, null, false)
            collectStickerUrls(row, urls)
        }
        val variantUrls = if (set.variants.isEmpty()) emptyList() else synchronized(lock) { manifests.values.toList() }
        for ((_, man) in variantUrls) {
            val arr = man.optJSONArray("variants") ?: continue
            val sid = man.optString("stickerId", "")
            for (i in 0 until arr.length()) {
                val v = arr.optJSONObject(i) ?: continue
                if (v.optString("id") !in set.variants) continue
                val files = v.optJSONObject("files") ?: continue
                for (k in arrayOf("motion", "once", "sheet", "poster")) {
                    MediaCode.mediaUrl(files.optJSONObject(k)?.optStringOrNull("f"), sid, filesOrigin())?.let(urls::add)
                }
            }
        }
        purgeMediaUrls(urls)
        if (updateRecent { before -> before.filter { !set.isWithdrawn(it) } }) persistRecent()
    }

    private fun collectStickerUrls(row: BaseRow, out: MutableSet<String>) {
        MediaCode.mediaUrl(row.t, row.id, filesOrigin())?.let(out::add)
        val detail = synchronized(lock) { packs[row.slug] } ?: readPackStored(row.slug)
        val files = detail?.sticker(row.id)?.optJSONArray("files") ?: return
        for (i in 0 until files.length()) {
            MediaCode.mediaUrl(files.optJSONObject(i)?.optStringOrNull("f"), row.id, filesOrigin())?.let(out::add)
        }
    }

    private fun purgeMediaUrls(urls: Set<String>) {
        for (url in urls) {
            memoryMedia.remove(mediaMemKey(url, true))
            memoryMedia.remove(mediaMemKey(url, false))
            try {
                diskMedia?.delete(url)
            } catch (_: Throwable) {
            }
        }
    }

    // --- Storage (kw2: keys, values { h, at, data }) ---

    private fun ensureLoaded() {
        synchronized(loadLock) {
            if (loaded) return
            try {
                (rawStorage as? FileKwayriStorage)?.deleteLegacy()
            } catch (_: Throwable) {
            }
            val env = try {
                storage?.get(KEY_ROOT)?.let { JSONObject(it) }
            } catch (_: Throwable) {
                null
            }
            val data = env?.optJSONObject("data")
            val stored = data?.takeIf { it.optInt("v", -1) == RootDoc.VERSION }?.let { RootDoc.parse(it) }
            val withdrawn = readEnvelopeData(KEY_WITHDRAWN)
            synchronized(lock) {
                if (root == null && stored != null) {
                    root = stored
                    rootEtag = env.optStringOrNull("etag")
                    checkedAt = env.optLong("checkedAt", 0L)
                }
                if (withdrawnHash == null && withdrawn != null) {
                    withdrawnHash = withdrawn.first
                    withdrawnCache = parseWithdrawn(withdrawn.second)
                }
            }
            if (stored != null) lang = LocaleChain.pickLanguage(requestedTags(), stored.langs.keys)
            readRecentRaw()
            loaded = true
        }
    }

    private fun writeRoot(r: RootDoc, etag: String?, checked: Long) {
        val extra = StringBuilder()
        extra.append(",\"etag\":").append(if (etag == null) "null" else JSONObject.quote(etag))
        extra.append(",\"checkedAt\":").append(checked)
        writeEnvelope(KEY_ROOT, null, r.json.toString(), extra.toString())
    }

    /** Never throws: a storage failure keeps the in-memory copy (CACHE.md §3 item 6). */
    private fun writeEnvelope(key: String, hash: String?, rawData: String, extra: String = ""): Boolean {
        val s = storage ?: return false
        return try {
            val text = buildString(rawData.length + 96) {
                append("{\"h\":").append(if (hash == null) "null" else JSONObject.quote(hash))
                append(",\"at\":").append(clock())
                append(extra)
                append(",\"data\":").append(rawData).append('}')
            }
            s.set(key, text)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun deleteEnvelope(key: String) {
        try {
            storage?.delete(key)
        } catch (_: Throwable) {
        }
    }

    /** (hash, data object) of a stored value, or null. */
    private fun readEnvelopeData(key: String): Pair<String?, JSONObject>? {
        return try {
            val env = JSONObject(storage?.get(key) ?: return null)
            val data = env.optJSONObject("data") ?: return null
            env.optStringOrNull("h") to data
        } catch (_: Throwable) {
            null
        }
    }

    private fun readStoredHash(key: String): String? = readEnvelopeData(key)?.first

    private fun readBaseStored(): BaseFile? = readEnvelopeData(KEY_BASE)?.let { (h, d) -> BaseFile.parse(d, h) }

    private fun loadBaseStored(hash: String): BaseFile? {
        synchronized(lock) { base }?.let { if (it.hash == hash) return it }
        return readBaseStored()?.takeIf { it.hash == hash }
    }

    private fun readLangStored(code: String): LangFile? =
        readEnvelopeData(langKey(code))?.let { (h, d) -> LangFile.parse(d, h, code) }

    private fun loadLangStored(code: String, hash: String): LangFile? {
        synchronized(lock) { langFile }?.let { if (it.lang == code && it.hash == hash) return it }
        return readLangStored(code)?.takeIf { it.hash == hash }
    }

    private fun readPackStored(slug: String): PackDetail? =
        readEnvelopeData(packKey(slug))?.let { (h, d) -> PackDetail.parse(d, h, slug) }

    private fun loadPackStored(slug: String, hash: String): PackDetail? = readPackStored(slug)?.takeIf { it.hash == hash }

    private fun readVariantIndexStored(): Pair<String, JSONObject>? =
        readEnvelopeData(KEY_VARIANTS)?.let { (h, d) -> if (h != null && d.optJSONObject("stickers") != null) h to d else null }

    private fun loadManifestStored(stickerId: String, m: String): Pair<String, JSONObject>? =
        readEnvelopeData(variantKey(stickerId))?.takeIf { it.first == m && it.second.optJSONArray("variants") != null }
            ?.let { (h, d) -> (h ?: m) to d }

    private fun summaryOf(p: BasePack, lf: LangFile?): CollectionSummary = CollectionSummary(
        id = p.slug,
        name = lf?.packs?.get(p.slug) ?: p.slug,
        summary = null,
        cover = MediaCode.mediaUrl(p.cover, p.slug, filesOrigin()),
        count = p.count,
        animated = p.animated,
        publishedAt = p.publishedAt
    )

    private fun networkError() =
        KwayriException(KwayriErrorCode.NETWORK, "[kwayri] stickers are not downloaded yet and the network is unavailable")

    /** Runs [block]; WITHDRAWN, NETWORK and APP_* registration errors pass through, anything else becomes [fallback]. */
    private inline fun <T> guarded(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (e: KwayriException) {
            if (e.code == KwayriErrorCode.WITHDRAWN ||
                e.code == KwayriErrorCode.NETWORK ||
                e.code == KwayriErrorCode.APP_ID_REQUIRED ||
                e.code == KwayriErrorCode.APP_ID_INVALID ||
                e.code == KwayriErrorCode.APP_SUSPENDED ||
                e.code == KwayriErrorCode.APP_ORIGIN_DENIED
            ) throw e
            fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    private inline fun <T> safely(fallback: T, block: () -> T): T {
        return try {
            block()
        } catch (_: Throwable) {
            fallback
        }
    }

    private suspend fun <T> runIo(block: () -> T): T = suspendCoroutine { cont ->
        executeAsync(block) { res ->
            res.fold(onSuccess = { cont.resume(it) }, onFailure = { cont.resumeWithException(it) })
        }
    }

    fun clearCache() {
        synchronized(lock) {
            root = null
            rootEtag = null
            checkedAt = 0L
            failAt = 0L
            failWaitMs = 0L
            rateLimitedAt = 0L
            rateLimitWaitMs = 0L
            diskRootSynced = true
            base = null
            langFile = null
            packs.clear()
            withdrawnHash = null
            variantIndex = null
            manifests.clear()
            fileFailUntil.clear()
        }
        withdrawnCache = SearchEngine.WithdrawnSet()
        (parent ?: this).recentMemory = null
        (parent ?: this).recentDirty = false
        memoryMedia.clear()
        try {
            diskMedia?.clear()
            (storage as? FileKwayriStorage)?.clearAll()
            (storage as? PrefixKwayriStorage)?.clearIfFileBacked()
        } catch (_: Throwable) {
        }
    }

    init {
        // Disk only (no network): warm the small root/withdrawn state off the caller's thread.
        try {
            executor.execute { safely(Unit) { ensureLoaded() } }
        } catch (_: Throwable) {
        }
    }

    companion object {
        internal const val KEY_ROOT = "kw2:root"
        internal const val KEY_BASE = "kw2:base"
        internal const val KEY_LANG_PREFIX = "kw2:lang:"
        internal const val KEY_PACK_PREFIX = "kw2:pack:"
        internal const val KEY_WITHDRAWN = "kw2:withdrawn"
        internal const val KEY_VARIANTS = "kw2:variants"
        internal const val KEY_VARIANT_PREFIX = "kw2:variant:"
        internal const val KEY_RECENT = "kw2:recent:sticker"

        private const val CONSOLE_URL = "https://platform.kwayri.ai/console"
        private const val MAX_RECENT = 24
        private const val MAX_MEMORY_JSON = 64
        private const val MOTION_PARALLEL = 6
        private const val ROOT_TIMEOUT_MS = 8_000L
        private const val HOUR_MS = 60L * 60L * 1000L
        private const val MAX_WAIT_MS = 24L * HOUR_MS
        private const val FILE_BACKOFF_MS = 60_000L
        private const val UNKNOWN_ID_RECHECK_MS = 10L * 60L * 1000L
        private const val FIRST_RUN_RETRY_MS = 10_000L
        private const val DEFAULT_MEDIA_PAUSE_MS = 60_000L

        private fun parseAppGateError(body: ByteArray): KwayriErrorCode {
            val code = try {
                JSONObject(String(body, Charsets.UTF_8)).optString("error", "")
            } catch (_: Throwable) {
                ""
            }
            return when (code) {
                "APP_SUSPENDED" -> KwayriErrorCode.APP_SUSPENDED
                "APP_ORIGIN_DENIED" -> KwayriErrorCode.APP_ORIGIN_DENIED
                else -> KwayriErrorCode.APP_ID_INVALID
            }
        }

        private fun langKey(code: String) = "$KEY_LANG_PREFIX$code"
        private fun packKey(slug: String) = "$KEY_PACK_PREFIX$slug"
        private fun variantKey(stickerId: String) = "$KEY_VARIANT_PREFIX$stickerId"
        private fun langPath(code: String, h: String) = "l/${LocaleChain.encodeUriComponent(code)}.$h.json"
        private fun packPath(slug: String, h: String) = "p/${LocaleChain.encodeUriComponent(slug)}.$h.json"
        private fun manifestPath(stickerId: String, m: String) = "variants/${LocaleChain.encodeUriComponent(stickerId)}/$m.json"

        internal fun sha16(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val sb = StringBuilder(16)
            for (i in 0 until 8) {
                val v = digest[i].toInt() and 0xff
                sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
            }
            return sb.toString()
        }

        private const val HEX = "0123456789abcdef"

        private fun <K, V> lruMap(max: Int): LinkedHashMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > max
        }

        /** True only on the Android main thread (false in plain JVM tests). */
        internal fun isMainThread(): Boolean = try {
            val main = android.os.Looper.getMainLooper()
            main != null && main.thread === Thread.currentThread()
        } catch (_: Throwable) {
            false
        }

        /** Retry-After as seconds or an HTTP date → milliseconds (capped at 24 h), or null. */
        internal fun retryAfterMs(headers: Map<String, String>): Long? {
            val raw = headers["retry-after"]?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            raw.toLongOrNull()?.let { return (it * 1000L).coerceIn(0L, MAX_WAIT_MS) }
            return try {
                val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }
                val at = fmt.parse(raw)?.time ?: return null
                (at - System.currentTimeMillis()).coerceIn(0L, MAX_WAIT_MS)
            } catch (_: Throwable) {
                null
            }
        }
    }
}
