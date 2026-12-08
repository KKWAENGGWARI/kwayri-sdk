package ai.kwayri.stickers

data class CollectionRef(
    val id: String,
    val name: String
)

data class AssetFile(
    val format: String,
    val w: Int,
    val h: Int,
    val bytes: Long?,
    val url: String,
    val preset: String,
    val frames: Int? = null,
    val cols: Int? = null,
    /** Sprite sheets only: absolute address of the frame table (decoded from the manifest's `json` code). */
    val json: String? = null
)

data class VariantCreator(
    val id: String,
    val handle: String? = null,
    val name: String? = null,
    val official: Boolean = false
)

data class VariantFiles(
    val motion: AssetFile?,
    val once: AssetFile? = null,
    val sheet: AssetFile? = null,
    val poster: AssetFile? = null
)

/**
 * One animation variant of a sticker, created by Kwayri or a contributor (ASSET.md §6).
 */
data class Variant(
    val id: String,
    val stickerId: String,
    val creatorId: String,
    val creator: VariantCreator = VariantCreator(id = creatorId),
    val frameCount: Int? = null,
    val fps: Double? = null,
    val frameDurationsMs: List<Int>? = null,
    val durationMs: Int? = null,
    val score7d: Double = 0.0,
    val publishedAt: Long? = null,
    val files: VariantFiles = VariantFiles(motion = null)
)

/**
 * Selection result emitted by KwayriVariantPicker / KwayriVariantPickerView.
 * `variantId == null` represents the still (non-animated) sticker image.
 */
data class VariantSelection(
    val stickerId: String,
    val variantId: String?
)

object KwayriAnimate {
    const val OFF = "off"
    const val BEST = "best"
    const val RANDOM = "random"
}

/** `get`/`collection`의 `motion` 값(ASSET.md §1). 이 값을 줄 때만 공식 움직임 파일이 Asset에 들어간다(JS·API·MCP와 같은 값). */
object KwayriMotion {
    const val INCLUDE = "include"
}

object KwayriTrigger {
    const val VISIBLE = "visible"
    const val HOVER = "hover"
    const val PRESS = "press"
}

object KwayriRepeat {
    const val LOOP = "loop"
    const val ONCE = "1"
}

data class Attribution(
    val text: String = DEFAULT_TEXT,
    val url: String = DEFAULT_URL,
    val html: String = DEFAULT_HTML
) {
    companion object {
        const val DEFAULT_TEXT = "AI sticker by Kwayri"
        const val DEFAULT_URL = "https://kwayri.ai"
        const val DEFAULT_HTML = "<a href=\"https://kwayri.ai\">AI sticker by Kwayri</a>"
        val DEFAULT = Attribution()
    }
}

data class License(
    val code: String = "kwayri-stickers",
    val url: String
)

data class Credentials(
    val c2pa: Boolean = true,
    val firstPublished: String?
)

data class AssetLinks(
    val page: String,
    val embed: String,
    val oembed: String
)

data class Asset(
    val id: String,
    val kind: String = "sticker",
    val collection: CollectionRef,
    val title: String,
    val keywords: List<String>,
    val usage: String?,
    val lang: String,
    val animated: Boolean,
    val files: List<AssetFile>,
    val attribution: Attribution,
    val license: License,
    val credentials: Credentials,
    val links: AssetLinks,
    val variant: Variant? = null,
    /**
     * 움직임은 opt-in이다(ASSET.md §1): 이 스티커에 공식 움직임이 있어 `motion = "include"`로 받을 수 있으면 true.
     * 주소는 담지 않는다. [animated]는 이 Asset의 [files]에 움직이는 파일이 실제로 들어 있는지다.
     */
    val motionAvailable: Boolean = false
)

data class CollectionSummary(
    val id: String,
    val name: String,
    val summary: String?,
    val cover: String?,
    val count: Int,
    val animated: Boolean,
    val publishedAt: String?
)

data class CollectionDetail(
    val collection: CollectionSummary,
    val stickers: List<Asset>
)

data class EmotionChip(
    val id: String,
    val label: String
)

data class SearchOptions(
    val emotion: String? = null,
    val limit: Int = 48,
    val offset: Int = 0
)

/**
 * Reason a [KwayriClient] subscription listener was notified (CACHE.md §3).
 */
enum class KwayriChange {
    /** Catalog, language, variants, or withdrawn list changed. */
    UPDATE,
    /** Only the device-local recent sticker list changed. */
    RECENT
}

enum class KwayriErrorCode {
    WITHDRAWN,
    NETWORK,
    RATE_LIMITED,
    API_ERROR,
    INVALID_RESPONSE,
    APP_ID_REQUIRED,
    APP_ID_INVALID,
    APP_SUSPENDED,
    APP_ORIGIN_DENIED
}

class KwayriException(
    val code: KwayriErrorCode,
    message: String,
    val apiCode: String? = null,
    val retryAfterSeconds: Int? = null,
    cause: Throwable? = null
) : RuntimeException(message, cause)

interface KwayriStorage {
    fun get(key: String): String?
    fun set(key: String, value: String)
    fun delete(key: String)
}

data class HttpResponse(
    val statusCode: Int,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap()
)

interface HttpTransport {
    fun get(url: String, headers: Map<String, String> = emptyMap()): HttpResponse

    /**
     * Same as [get] with a total time limit that covers the whole body (CACHE.md §3.3). The default implementation
     * ignores the limit; the built-in transport enforces it.
     */
    fun get(url: String, headers: Map<String, String>, timeoutMs: Long): HttpResponse = get(url, headers)
}

/**
 * Opt-in popularity telemetry configuration (TELEMETRY.md).
 * Off by default; enabling allows anonymous pick/usage signals to contribute to popularity rankings.
 */
data class TelemetryConfig(
    val enabled: Boolean = false,
    val project: String? = null,
    val endpoint: String? = null
)

object TelemetrySignalType {
    const val RENDER = "render"
    const val COPY = "copy"
    const val SAVE = "save"
    const val PICK = "pick"
    const val VARIANT_PICK = "variant_pick"
}

data class TelemetrySignalData(
    val stickerId: String? = null,
    val variantId: String? = null,
    val packId: String? = null,
    val lang: String? = null,
    val n: Int = 1
)

interface KwayriTelemetry {
    fun record(type: String, data: TelemetrySignalData): Boolean
    fun flush()
    fun setEnabled(enabled: Boolean)
    fun close()
}

/**
 * Client settings.
 *
 * - [key]: platform key. Reading is the same static delivery with or without a key (CACHE.md §5) — the key only
 *   travels with opt-in usage signals. [apiOrigin] is kept for that and for server integrations.
 * - [refreshIntervalMs]: how long a catalog check stays fresh (default 24 h, plus a per-device 0–10% spread).
 * - [foregroundRefreshIntervalMs]: no longer used — coming to the foreground follows [refreshIntervalMs].
 * - [readTimeoutMs]: total limit for one data request including its body (default 15 s; the root check uses at most 8 s).
 */
data class KwayriConfig(
    val lang: String? = null,
    val origin: String = DEFAULT_ORIGIN,
    val key: String? = null,
    val apiOrigin: String = DEFAULT_API_ORIGIN,
    val cacheEnabled: Boolean = true,
    val storage: KwayriStorage? = null,
    val maxMemoryImages: Int = 200,
    val maxDiskMediaBytes: Long = DEFAULT_DISK_CACHE_BYTES,
    val refreshIntervalMs: Long = DEFAULT_REFRESH_INTERVAL_MS,
    val foregroundRefreshIntervalMs: Long = DEFAULT_FOREGROUND_REFRESH_MS,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 15_000,
    val site: String = DEFAULT_ORIGIN,
    val telemetry: TelemetryConfig = TelemetryConfig(),
    val appId: String? = null,
    val dev: Boolean? = null
) {
    constructor(
        lang: String? = null,
        origin: String = DEFAULT_ORIGIN,
        key: String? = null,
        apiOrigin: String = DEFAULT_API_ORIGIN,
        cacheEnabled: Boolean = true,
        storage: KwayriStorage? = null,
        maxMemoryImages: Int = 200,
        maxDiskMediaBytes: Long = DEFAULT_DISK_CACHE_BYTES,
        refreshIntervalMs: Long = DEFAULT_REFRESH_INTERVAL_MS,
        foregroundRefreshIntervalMs: Long = DEFAULT_FOREGROUND_REFRESH_MS,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 15_000,
        site: String = DEFAULT_ORIGIN,
        telemetry: Boolean,
        appId: String? = null,
        dev: Boolean? = null
    ) : this(
        lang = lang,
        origin = origin,
        key = key,
        apiOrigin = apiOrigin,
        cacheEnabled = cacheEnabled,
        storage = storage,
        maxMemoryImages = maxMemoryImages,
        maxDiskMediaBytes = maxDiskMediaBytes,
        refreshIntervalMs = refreshIntervalMs,
        foregroundRefreshIntervalMs = foregroundRefreshIntervalMs,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = readTimeoutMs,
        site = site,
        telemetry = TelemetryConfig(enabled = telemetry),
        appId = appId,
        dev = dev
    )

    companion object {
        const val DEFAULT_ORIGIN = "https://stickers.kwayri.ai"
        const val DEFAULT_API_ORIGIN = "https://api.kwayri.ai/v1/stickers"
        const val DEFAULT_DISK_CACHE_BYTES = 64L * 1024L * 1024L
        const val DEFAULT_REFRESH_INTERVAL_MS = 24L * 60L * 60L * 1000L
        const val DEFAULT_FOREGROUND_REFRESH_MS = 15L * 60L * 1000L
    }
}
