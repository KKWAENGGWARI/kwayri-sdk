import Foundation
#if canImport(ImageIO)
import ImageIO
#endif
#if canImport(UIKit)
import UIKit
#endif

public enum Kwayri {
    private static let lock = NSLock()
    private static var _config = KwayriConfig()
    private static var _defaultClient: KwayriClient?

    public static func configure(_ config: KwayriConfig) {
        lock.lock()
        defer { lock.unlock() }
        _config = config
        _defaultClient = nil
    }

    public static var defaultClient: KwayriClient {
        lock.lock()
        defer { lock.unlock() }
        if let existing = _defaultClient {
            return existing
        }
        let created = KwayriClient(config: _config)
        _defaultClient = created
        return created
    }
}

/// Reads the public catalog (delivery v2 — docs/DELIVERY.md, CACHE.md v3, ASSET.md v3).
///
/// - Nothing goes over the network until data is first needed (draw, search, list).
/// - The root `data/version.json` is checked at most once a day (+ 0–10% per-device jitter) with `If-None-Match`.
/// - It reads `b.<H>.json` (base), one `l/<L>.<H>.json` (the device language), and `p/<slug>.<H>.json` only for packs
///   that are drawn or opened. Picture addresses are decoded from opaque codes (`KwayriMediaCode`).
/// - Every network, parse, decode or storage failure ends in the last good copy or an empty slot. Only `get`
///   throws, and only `withdrawn` or a first-run `network` error.
public final class KwayriClient: @unchecked Sendable {
    public static let keyRoot = "kw2:root"
    public static let keyBase = "kw2:base"
    public static let keyLangPrefix = "kw2:lang:"
    public static let keyPackPrefix = "kw2:pack:"
    public static let keyWithdrawn = "kw2:withdrawn"
    public static let keyVariants = "kw2:variants"
    public static let keyVariantPrefix = "kw2:variant:"
    /// 팩 한 번 열 때 공식 움직임(변형 파일)을 동시에 읽는 수(Android MOTION_PARALLEL과 같다).
    static let motionParallel = 6
    public static let keyRecent = "kw2:recent:sticker"

    static let rootTimeout: TimeInterval = 8
    static let mediaTimeout: TimeInterval = 30
    static let failureRetry: TimeInterval = 60 * 60
    /// Delivery format and its root address are frozen together (DELIVERY.md §6): format 2 lives at `data/version.json`
    /// forever; an incompatible format gets a new root path, never this one. Same table as js/test/fixtures/delivery-roots.json.
    static let deliveryFormat = 2
    static let rootPath = "data/version.json"
    static let firstInstallRetry: TimeInterval = 10
    static let negativeCache: TimeInterval = 60
    static let mediaPauseDefault: TimeInterval = 60
    static let maxRetryAfter: TimeInterval = 24 * 60 * 60
    static let maxMemoryJSON = 64
    static let unknownPackRecheck: TimeInterval = 10 * 60
    private static let maxRecent = 24

    public let config: KwayriConfig
    public let origin: String
    public let site: String
    public let apiOrigin: String
    public let appId: String?
    public let isKeyMode: Bool
    private let bundleId: String?
    private let isDevMode: Bool
    private let rootRequestPath: String

    /// The language in use (ASSET.md §3): the app's `lang`, else the device languages, matched to the catalog list.
    public var lang: String {
        withStateLock { currentLang }
    }

    /// `[lang, its first subtag, "en", "ko"]` without repeats.
    public var localeChain: [String] {
        let (current, list) = withStateLock { (currentLang, Self.languageList(root)) }
        return LocaleChain.buildChain(current, list: list)
    }

    private let transport: KwayriHTTPTransport
    private let urlTransport: URLSessionTransport?
    private let cacheDirURL: URL?
    private let isDerivedLangClient: Bool
    /// Set on a language view made by `forLang`: the client whose telemetry, image caches and recent list it shares (R46).
    /// Weak: the parent keeps its views (`langClients`), not the other way round.
    private weak var parent: KwayriClient?
    private let storage: KwayriStorage?
    private let legacyFileStorage: FileKwayriStorage?
    private let telemetry: KwayriTelemetry?
    let diskMedia: DiskMediaLRUCache?
    private let memoryMedia: MemoryLRUCache<String, Data>
    private let clock: @Sendable () -> Date
    private let logger: @Sendable (String) -> Void
    private let jitter: Double
    private let rootTimeout: TimeInterval
    private let deviceLanguages: @Sendable () -> [String]

    private let loadLock = NSLock()
    private var loaded = false
    private var loadTask: Task<Void, Never>?

    private let stateLock = NSLock()
    private var memoryJson: [String: Envelope] = [:]
    private var memoryOrder: [String] = []
    private var appLang: String?
    private var root: [String: Any]?
    private var rootEtag: String?
    private var lastCheckAt: Double = 0
    private var nextAttemptAt: Double = 0
    private var rateLimitedUntil: Double = 0
    private var warnedUnsupported = false
    private var authError: KwayriError?
    private var warnedDevNoAppId = false
    private var dataUsed = false
    private var langInUse: String?
    private var currentLang: String
    private var baseCache: BaseIndex?
    private var langCache: (key: String, hash: String?, file: ToAsset.LangFile)?
    private var withdrawnCache = SearchEngine.WithdrawnSet()
    private var listeners: [UUID: @Sendable (KwayriChange) -> Void] = [:]
    private var langClients: [String: KwayriClient] = [:]
    private var inFlightCheck: Task<Bool, Never>?
    private var inFlightJSON: [String: Task<JSONBox?, Never>] = [:]
    private var failedUntil: [String: Double] = [:]
    private var inFlightLangUpgrade = false
    private var inFlightMedia: [String: Task<Data, Error>] = [:]
    private var mediaPausedUntil: Double = 0
    private var lastUnknownPackCheck: Double = -Double.infinity
    private var foregroundObserver: NSObjectProtocol?

    private struct Envelope {
        let hash: String?
        let at: Double
        let data: [String: Any]
    }

    private struct BaseIndex {
        let hash: String?
        let ids: [String]
        let rowById: [String: [String: Any]]
        let packBySlug: [String: [String: Any]]
        let packs: [[String: Any]]
        let stickers: [[String: Any]]
    }

    struct JSONBox: @unchecked Sendable {
        let value: [String: Any]
    }

    public convenience init(config: KwayriConfig = KwayriConfig()) {
        let cacheDir: URL?
        if config.cacheEnabled {
            let base = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            cacheDir = base?.appendingPathComponent("kwayri", isDirectory: true)
        } else {
            cacheDir = nil
        }
        let urlTransport = URLSessionTransport(
            cacheDirectory: cacheDir,
            maxDiskBytes: config.maxDiskMediaBytes,
            timeout: config.requestTimeout
        )
        self.init(
            cacheDir: cacheDir,
            config: config,
            transport: urlTransport,
            urlTransport: urlTransport,
            clock: { Date() },
            logger: { msg in print(msg) }
        )
    }

    init(
        cacheDir: URL?,
        config: KwayriConfig,
        transport: KwayriHTTPTransport,
        urlTransport: URLSessionTransport? = nil,
        clock: @escaping @Sendable () -> Date = { Date() },
        logger: @escaping @Sendable (String) -> Void = { print($0) },
        jitter: Double? = nil,
        deviceLanguages: (@Sendable () -> [String])? = nil,
        rootTimeout: TimeInterval = KwayriClient.rootTimeout,
        parent: KwayriClient? = nil,
        bundleId: String? = Bundle.main.bundleIdentifier,
        isDebugBuild: Bool? = nil
    ) {
        self.rootTimeout = rootTimeout
        self.cacheDirURL = cacheDir
        // A language view only reads its own language file: telemetry, both image caches and the recent list are the
        // parent's (one sender, one disk LRU over one folder, one recent list for every picker language).
        self.isDerivedLangClient = parent != nil
        self.parent = parent
        self.config = config
        self.origin = ToAsset.trimTrailingSlashes(config.origin)
        self.site = ToAsset.trimTrailingSlashes(config.site)
        self.apiOrigin = ToAsset.trimTrailingSlashes(config.apiOrigin)
        let trimmedAppId = config.appId?.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedAppId = (trimmedAppId?.isEmpty ?? true) ? nil : trimmedAppId
        self.appId = resolvedAppId
        let trimmedBundle = bundleId?.trimmingCharacters(in: .whitespacesAndNewlines)
        let resolvedBundle = (trimmedBundle?.isEmpty ?? true) ? nil : trimmedBundle
        self.bundleId = resolvedBundle
        #if DEBUG
        let compiledDebug = true
        #else
        let compiledDebug = false
        #endif
        self.isDevMode = config.dev ?? isDebugBuild ?? compiledDebug
        if let resolvedAppId {
            var path = "\(Self.rootPath)?app=\(LocaleChain.encodeURIComponent(resolvedAppId))"
            if let resolvedBundle {
                path += "&bundle=\(LocaleChain.encodeURIComponent(resolvedBundle))"
            }
            self.rootRequestPath = path
        } else {
            self.rootRequestPath = Self.rootPath
        }
        self.isKeyMode = !(config.key?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true)
        self.transport = transport
        self.urlTransport = urlTransport
        self.clock = clock
        self.logger = logger
        self.jitter = min(max(jitter ?? Double.random(in: 0...0.1), 0), 0.1)
        let languages = deviceLanguages ?? { Locale.preferredLanguages }
        self.deviceLanguages = languages
        self.memoryMedia = parent?.memoryMedia ?? MemoryLRUCache<String, Data>(maxEntries: config.maxMemoryImages)
        self.appLang = config.lang
        self.currentLang = Self.pickLanguage(appLang: config.lang, device: languages(), list: LocaleChain.supportedLocales)

        var fileStorage: FileKwayriStorage?
        if !config.cacheEnabled {
            self.storage = nil
            self.diskMedia = nil
        } else {
            let baseStorage: KwayriStorage?
            if let custom = config.storage {
                baseStorage = custom
            } else if let cacheDir {
                let fs = FileKwayriStorage(dir: cacheDir.appendingPathComponent("kv", isDirectory: true))
                fileStorage = fs
                baseStorage = fs
            } else {
                baseStorage = nil
            }
            if let baseStorage {
                if self.origin == KwayriConfig.defaultOrigin {
                    self.storage = baseStorage
                } else {
                    self.storage = PrefixKwayriStorage(delegate: baseStorage, prefix: "\(self.origin)|")
                }
            } else {
                self.storage = nil
            }
            if let cacheDir {
                self.diskMedia = parent?.diskMedia ?? DiskMediaLRUCache(
                    dir: cacheDir.appendingPathComponent("media", isDirectory: true),
                    maxBytes: config.maxDiskMediaBytes
                )
            } else {
                self.diskMedia = nil
            }
        }
        self.legacyFileStorage = fileStorage
        var effectiveTelemetry = config.telemetry
        if (effectiveTelemetry.project?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ?? true), let resolvedAppId {
            effectiveTelemetry.project = resolvedAppId
        }
        self.telemetry = parent?.telemetry ?? (effectiveTelemetry.enabled
            ? createTelemetry(config: effectiveTelemetry, origin: self.origin, lang: self.currentLang, key: config.key)
            : nil)

        // No network and no disk reads on the creating thread (CACHE.md §3.1): the held state is read in the
        // background, read APIs wait for it, and the first data use checks the catalog.
        if !isDerivedLangClient {
            registerForegroundNotification()
        }
        loadTask = Task.detached(priority: .utility) { [weak self] in
            self?.ensureLoaded()
        }
    }

    /// Waits until the held state (root, withdrawn list) has been read from storage.
    private func ready() async {
        if let loadTask {
            await loadTask.value
        }
        ensureLoaded()
    }

    deinit {
        if let obs = foregroundObserver {
            NotificationCenter.default.removeObserver(obs)
        }
    }

    private func registerForegroundNotification() {
        #if canImport(UIKit)
        foregroundObserver = NotificationCenter.default.addObserver(
            forName: UIApplication.willEnterForegroundNotification,
            object: nil,
            queue: nil
        ) { [weak self] _ in
            self?.onAppForeground()
        }
        #endif
    }

    /// Loads the stored root and withdrawn list once (disk only, no network).
    private func ensureLoaded() {
        loadLock.lock()
        defer { loadLock.unlock() }
        if loaded { return }
        loaded = true
        if let raw = storage?.get(Self.keyRoot),
           let obj = parseJSONObject(raw),
           let data = obj["data"] as? [String: Any],
           Self.isValidRoot(data) {
            let etag = ToAsset.nonEmptyString(obj["etag"])
            let checked = Self.doubleValue(obj["checkedAt"]) ?? 0
            withStateLock {
                root = data
                rootEtag = etag
                lastCheckAt = checked
                currentLang = Self.pickLanguage(appLang: appLang, device: deviceLanguages(), list: Self.languageList(data))
            }
        }
        if let env = readEnvelope(Self.keyWithdrawn) {
            let parsed = parseWithdrawn(env.data)
            withStateLock { withdrawnCache = parsed }
        }
        // A device that searched before keeps "uses a language file" across restarts (so a language change
        // fetches the new file and checks keep it current).
        let (current, list) = withStateLock { (currentLang, Self.languageList(root)) }
        let held = (LocaleChain.buildChain(current, list: list) + list + LocaleChain.supportedLocales)
            .first { storageHas(Self.keyLangPrefix + $0) }
        if let held { withStateLock { if langInUse == nil { langInUse = held } } }
        // Caches written by delivery v1 (`kw1:`) are never read again (CACHE.md §3.2) — free the space.
        legacyFileStorage?.removeLegacy(marker: "kw1_")
    }

    /// Call when the app comes to the foreground (done automatically on UIKit).
    /// Re-reads the device languages and checks the catalog when this run has used data and the day has passed.
    public func onAppForeground() {
        Task {
            await self.ready()
            self.applyLanguage()
            if self.withStateLock({ self.dataUsed }) && self.isDue() {
                _ = self.startCheck()
            }
        }
    }

    /// Changes the language in place (no new client): `nil` follows the device languages again.
    /// Only the new language file is fetched; subscribers are told so views and the picker redraw.
    public func setLang(_ lang: String?) {
        let trimmed = lang?.trimmingCharacters(in: .whitespacesAndNewlines)
        withStateLock { appLang = (trimmed?.isEmpty ?? true) ? nil : trimmed }
        Task {
            await self.ready()
            self.applyLanguage()
        }
    }

    /// Re-reads the app/device language against the catalog list; on a change, tells subscribers and fetches the
    /// new language file in the background (the held file answers until it arrives — CACHE.md §3.1).
    private func applyLanguage() {
        let (changed, usesLanguage, current) = withStateLock { () -> (Bool, Bool, [String: Any]?) in
            let next = Self.pickLanguage(appLang: appLang, device: deviceLanguages(), list: Self.languageList(root))
            let changed = next != currentLang
            currentLang = next
            return (changed, langInUse != nil, root)
        }
        guard changed else { return }
        notifySubscribers(.update)
        if usesLanguage, let current {
            Task {
                if await self.languageFile(root: current, allowFetch: true) != nil { self.notifySubscribers(.update) }
            }
        }
    }

    /// Returns a language view for `requestedLang`: the same configuration (origin, site, key, cache/storage, transport)
    /// and this client's telemetry, image caches and recent list — only the language file differs. Returns `self` when
    /// `requestedLang` is nil/empty or already matches this client's language; otherwise one view per language.
    func forLang(_ requestedLang: String?) -> KwayriClient {
        guard let raw = requestedLang?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return self
        }
        let (current, list) = withStateLock { (currentLang, Self.languageList(root)) }
        let target = LocaleChain.pickLocale(raw, list: list) ?? raw
        if target == current {
            return self
        }
        return withStateLock {
            if let existing = langClients[target] {
                return existing
            }
            var derivedConfig = config
            derivedConfig.lang = target
            let created = KwayriClient(
                cacheDir: cacheDirURL,
                config: derivedConfig,
                transport: transport,
                urlTransport: urlTransport,
                clock: clock,
                logger: logger,
                jitter: jitter,
                deviceLanguages: deviceLanguages,
                rootTimeout: rootTimeout,
                parent: self,
                bundleId: bundleId,
                isDebugBuild: isDevMode
            )
            langClients[target] = created
            return created
        }
    }

    public func attribution() -> Attribution { .default }

    @discardableResult
    public func subscribe(_ listener: @escaping @Sendable (KwayriChange) -> Void) -> @Sendable () -> Void {
        let id = UUID()
        withStateLock { listeners[id] = listener }
        return { [weak self] in
            self?.withStateLock { _ = self?.listeners.removeValue(forKey: id) }
        }
    }

    private func notifySubscribers(_ change: KwayriChange) {
        let current = withStateLock { Array(listeners.values) }
        for fn in current { fn(change) }
    }

    /// From the withdrawn list held in memory (never blocks; read APIs wait for the stored list first).
    public func isWithdrawn(_ id: String) -> Bool {
        withStateLock { withdrawnCache.isWithdrawn(id) }
    }

    public func isVariantWithdrawn(_ variantId: String) -> Bool {
        withStateLock { withdrawnCache.isVariantWithdrawn(variantId) }
    }

    public func logWithdrawnWarning(_ id: String) {
        logger("[kwayri] sticker \(id) is no longer available")
    }

    /// Opt-in usage signal hook (TELEMETRY.md).
    /// Records nothing unless configured with `telemetry: true` / `TelemetryConfig(enabled: true)`
    /// and a telemetry sender is active. Never blocks or throws.
    @discardableResult
    public func signal(_ type: String, data: TelemetrySignalData = TelemetrySignalData()) -> Bool {
        telemetry?.record(type: type, data: data) ?? false
    }

    /// Releases listeners, the foreground observer, derived lang clients, and stops/clears any active telemetry queue.
    public func close() {
        if !isDerivedLangClient { telemetry?.close() } // a language view leaves the parent's sender running
        let (obs, derived) = withStateLock { () -> (NSObjectProtocol?, [KwayriClient]) in
            listeners.removeAll()
            let o = foregroundObserver
            foregroundObserver = nil
            let d = Array(langClients.values)
            langClients.removeAll()
            return (o, d)
        }
        if let obs {
            NotificationCenter.default.removeObserver(obs)
        }
        for child in derived {
            child.close()
        }
    }

    // MARK: - Public API

    /// One sticker as an Asset (input A — its pack detail and the language file). `nil` when it does not exist.
    /// Throws `KwayriError.withdrawn`, or `KwayriError.network` when nothing has ever been received.
    ///
    /// 기본은 정지 그림(original/thumb/플랫폼 프리셋)과 움직임 힌트 `motionAvailable`만 준다.
    /// `motion: KwayriMotion.include`일 때만 공식 움직임(`k-<id>`)을 files 끝에 preset "motion"으로 붙인다(ASSET.md §1).
    public func get(_ id: String, motion: String? = nil) async throws -> Asset? {
        try await fetchSingle(id, loadLanguage: true, motion: motion)
    }

    /// Like `get`, for drawing: base + pack detail only, never a language file — the title comes from the pack
    /// detail's per-language `label`, and `keywords` is empty.
    public func draw(_ id: String) async throws -> Asset? {
        try await fetchSingle(id, loadLanguage: false)
    }

    private func fetchSingle(_ id: String, loadLanguage: Bool, motion: String? = nil) async throws -> Asset? {
        let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return nil }
        await ready()
        if isWithdrawn(trimmed) {
            throw KwayriError.withdrawn(trimmed)
        }
        var (rootDoc, index) = try await requireBaseIndex()
        if isWithdrawn(trimmed) {
            throw KwayriError.withdrawn(trimmed)
        }
        let slug = ToAsset.packOfSticker(trimmed)
        if index.packBySlug[slug] == nil, await recheckForUnknownPack() {
            // Sent by someone holding a newer catalog: look at the root again right away, then draw.
            if isWithdrawn(trimmed) {
                throw KwayriError.withdrawn(trimmed)
            }
            (rootDoc, index) = try await requireBaseIndex()
            if isWithdrawn(trimmed) {
                throw KwayriError.withdrawn(trimmed)
            }
        }
        guard let packRow = index.packBySlug[slug] else { return nil }
        let detail: [String: Any]
        do {
            guard let got = try await packDetail(slug: slug, packRow: packRow) else { return nil }
            detail = got
        } catch {
            // Re-check withdrawn before falling back to the base thumbnail (a check or refresh may have withdrawn it).
            if isWithdrawn(trimmed) {
                throw KwayriError.withdrawn(trimmed)
            }
            // No pack detail and it cannot be fetched: keep going with the thumbnail the base already has (as Android).
            guard let row = index.rowById[trimmed] else {
                throw error
            }
            let langFile = loadLanguage ? await languageFile(root: rootDoc, allowFetch: true) : nil
            let moving = await motionOf(trimmed, marked: ToAsset.intValue(row["a"]) == 1, motion: motion)
            return ToAsset.fromBaseRow(row: row, packRow: packRow, lang: langFile, origin: dataOrigin, site: site, motionFile: moving)
        }
        if isWithdrawn(trimmed) {
            throw KwayriError.withdrawn(trimmed)
        }
        guard let sticker = (detail["stickers"] as? [[String: Any]])?.first(where: { ($0["id"] as? String) == trimmed }) else {
            return nil
        }
        // draw(): base + pack detail only — the title comes from the detail's per-language `label` (ASSET.md §2).
        let langFile = loadLanguage ? await languageFile(root: rootDoc, allowFetch: true) : nil
        let moving = await motionOf(trimmed, marked: ToAsset.intValue(sticker["a"]) == 1, motion: motion)
        return ToAsset.fromPackSticker(sticker: sticker, detail: detail, packRow: packRow, lang: langFile, chain: labelChain(rootDoc), origin: dataOrigin, site: site, motion: motion, motionFile: moving)
    }

    /// 움직임 opt-in(ASSET.md §1): `KwayriMotion.include`이고 스티커에 a:1 표시가 있을 때만 변형 파일을 읽어
    /// 공식 움직임(`k-<id>`, API가 붙이는 것과 같은 파일)의 motion을 돌려준다. 기본 경로는 변형 파일을 받지 않는다.
    /// a 표시가 없으면 nil — 옛 팩 상세에 남은 움직이는 파일은 ToAsset이 그대로 둔다.
    private func motionOf(_ stickerId: String, marked: Bool, motion: String?) async -> AssetFile? {
        guard ToAsset.wantsMotion(motion), marked else { return nil }
        return await variants(stickerId).first(where: { $0.id == "k-\(stickerId)" })?.files.motion
    }

    /// 팩 한 번 열 때 a:1 스티커들의 공식 움직임을 동시 `motionParallel`개까지 나눠 읽는다(JS collection의 Promise.all과 같은 결과).
    /// 콜드 캐시에서 매니페스트를 하나씩 기다리지 않게 한다. 기본(include 아님)은 아무것도 읽지 않는다.
    /// 부른 쪽이 취소되면 기다림을 바로 끊고(Deadline.run) 남은 매니페스트는 새로 띄우지 않는다(addTaskUnlessCancelled) — 빈 결과를 돌려준다.
    /// 매니페스트마다 자기 요청 시간 한도가 있으니 전체 한도는 차례 수(+변형 색인 한 번)만큼 둔다. 한도를 넘으면 정지 그림으로 답한다.
    private func motionsOf(_ markedIds: [String], motion: String?) async -> [String: AssetFile] {
        guard ToAsset.wantsMotion(motion), !markedIds.isEmpty else { return [:] }
        var seen = Set<String>()
        let ids = markedIds.filter { seen.insert($0).inserted }
        let rounds = (ids.count + Self.motionParallel - 1) / Self.motionParallel + 1
        let limit = max(config.requestTimeout, 0.05) * Double(rounds)
        let found = try? await Deadline.run(seconds: limit) { [self] in
            await withTaskGroup(of: (String, AssetFile?).self) { group in
                var next = 0
                while next < min(Self.motionParallel, ids.count) {
                    let sid = ids[next]
                    next += 1
                    group.addTaskUnlessCancelled { (sid, await self.motionOf(sid, marked: true, motion: motion)) }
                }
                var out: [String: AssetFile] = [:]
                for await (sid, file) in group {
                    if let file { out[sid] = file }
                    if next < ids.count {
                        let more = ids[next]
                        next += 1
                        group.addTaskUnlessCancelled { (more, await self.motionOf(more, marked: true, motion: motion)) }
                    }
                }
                return out
            }
        }
        return found ?? [:]
    }

    /// Keyword search on the device (CACHE.md §6). Results are input-B Assets (thumbnail only);
    /// `get(id)` gives the full Asset when one is picked.
    public func search(_ query: String, options: SearchOptions = SearchOptions()) async throws -> [Asset] {
        let (rootDoc, index) = try await requireBaseIndex()
        let langFile = await languageFile(root: rootDoc, allowFetch: true)
        guard let langFile else { return [] }
        let withdrawn = withStateLock { withdrawnCache }
        let found = SearchEngine.search(
            ids: index.ids,
            query: query,
            emotionId: options.emotion,
            lang: langFile,
            withdrawn: withdrawn,
            offset: options.offset,
            limit: options.limit
        )
        let filesBase = dataOrigin
        return found.compactMap { id in
            guard let row = index.rowById[id] else { return nil }
            return ToAsset.fromBaseRow(
                row: row,
                packRow: index.packBySlug[ToAsset.packOfSticker(id)],
                lang: langFile,
                origin: filesBase,
                site: site
            )
        }
    }

    /// Packs in catalog order (withdrawn packs left out).
    public func collections() async throws -> [CollectionSummary] {
        let (rootDoc, index) = try await requireBaseIndex()
        let langFile = await languageFile(root: rootDoc, allowFetch: true)
        let withdrawnPacks = withStateLock { withdrawnCache.packs }
        let filesBase = dataOrigin
        return index.packs.compactMap { row in
            guard let slug = row["slug"] as? String, !withdrawnPacks.contains(slug) else { return nil }
            return ToAsset.collectionSummary(packRow: row, lang: langFile, origin: filesBase)
        }
    }

    /// One pack with its stickers (input A). `nil` when it does not exist or was withdrawn.
    /// `motion`은 `get`과 같은 규칙(기본은 정지 그림만, `KwayriMotion.include`일 때만 공식 움직임).
    public func collection(_ id: String, motion: String? = nil) async throws -> CollectionDetail? {
        guard !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        await ready()
        if withStateLock({ withdrawnCache.packs.contains(id) }) { return nil }
        let (rootDoc, index) = try await requireBaseIndex()
        if withStateLock({ withdrawnCache.packs.contains(id) }) { return nil }
        guard let packRow = index.packBySlug[id] else { return nil }
        guard let detail = try await packDetail(slug: id, packRow: packRow) else { return nil }
        let langFile = await languageFile(root: rootDoc, allowFetch: true)
        guard let summary = ToAsset.collectionSummary(packRow: packRow, lang: langFile, origin: dataOrigin) else { return nil }
        let withdrawn = withStateLock { withdrawnCache }
        let chain = labelChain(rootDoc)
        let live = ((detail["stickers"] as? [[String: Any]]) ?? []).filter { item in
            guard let sid = item["id"] as? String, !sid.isEmpty else { return false }
            return !withdrawn.isWithdrawn(sid, packSlug: id)
        }
        let moving = await motionsOf(live.compactMap { ToAsset.intValue($0["a"]) == 1 ? $0["id"] as? String : nil }, motion: motion)
        try Task.checkCancellation()
        let assets = live.map { item in
            ToAsset.fromPackSticker(sticker: item, detail: detail, packRow: packRow, lang: langFile, chain: chain, origin: dataOrigin, site: site, motion: motion, motionFile: moving[(item["id"] as? String) ?? ""])
        }
        return CollectionDetail(collection: summary, stickers: assets)
    }

    /// Emotion chips of the language file, in order (CACHE.md §7). `[]` when there are none.
    public func emotions() async throws -> [EmotionChip] {
        let rootDoc = try await requireRoot()
        guard let langFile = await languageFile(root: rootDoc, allowFetch: true) else { return [] }
        return langFile.chips.map { EmotionChip(id: $0.id, label: $0.label) }
    }

    /// Warms what drawing needs: the pack detail (no language file) and the thumbnail picture.
    public func prefetch(_ ids: [String]) async {
        var seen = Set<String>()
        for id in ids where seen.insert(id).inserted {
            guard let asset = try? await draw(id),
                  let thumb = asset.files.first(where: { $0.preset == "thumb" }) ?? asset.files.first else { continue }
            _ = try? await loadMediaData(url: thumb.url)
        }
    }

    // MARK: - Variants (ASSET.md §6, CACHE.md §10): immutable, hash-named files

    /// Returns published, non-withdrawn animation variants of `id` in best order (ASSET.md §6).
    /// Pass `by` to restrict results to one `creatorId`. Never throws; returns `[]` offline.
    public func variants(_ id: String, by: String? = nil) async -> [Variant] {
        let trimmed = id.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        await ready()
        guard !isWithdrawn(trimmed) else { return [] }
        guard let rootDoc = await useData(),
              let manifest = await variantManifest(stickerId: trimmed, root: rootDoc),
              let rawVariants = manifest["variants"] as? [[String: Any]] else {
            return []
        }
        let filesBase = dataOrigin
        let parsed = KwayriVariants.sortBestOrder(rawVariants.map {
            KwayriVariants.toVariant(raw: $0, stickerId: trimmed, origin: filesBase)
        })
        let withdrawn = withStateLock { withdrawnCache }
        let byFilter = by.flatMap { $0.isEmpty ? nil : $0 }
        return parsed.filter { v in
            v.files.motion != nil
                && !withdrawn.isVariantWithdrawn(v.id)
                && (byFilter == nil || v.creatorId == byFilter)
        }
    }

    /// Returns one published, non-withdrawn variant by `variantId`, or `nil` if missing/withdrawn.
    public func variant(_ id: String, variantId: String) async -> Variant? {
        guard !id.isEmpty, !variantId.isEmpty else { return nil }
        return await variants(id).first(where: { $0.id == variantId })
    }

    /// Picks the animation variant to send with a message (ASSET.md §6.1).
    ///
    /// Call once when sending (`animate: .best` or `.random`), and **store the returned `variantId`
    /// in your message** (`nil` = still picture) so recipients draw the exact same motion
    /// (`animate: KwayriAnimate(message.variantId)`) even if popularity rankings change later.
    ///
    /// Never throws; returns `nil` when `animate == .off`, offline, or when no matching variant exists.
    public func resolveVariant(
        _ id: String,
        animate: KwayriAnimate = .best,
        previousVariantId: String? = nil,
        by: String? = nil,
        random: (() -> Double)? = nil
    ) async -> String? {
        guard !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !animate.isOff else {
            return nil
        }
        let list = await variants(id)
        return KwayriVariants.chooseVariant(
            list,
            animate: animate,
            previousVariantId: previousVariantId,
            by: by,
            random: random
        )
    }

    public func resolveVariant(
        _ id: String,
        animate: String,
        previousVariantId: String? = nil,
        by: String? = nil,
        random: (() -> Double)? = nil
    ) async -> String? {
        await resolveVariant(
            id,
            animate: KwayriAnimate(animate),
            previousVariantId: previousVariantId,
            by: by,
            random: random
        )
    }

    private func variantIndex(root rootDoc: [String: Any]) async -> [String: Any]? {
        guard let hash = ToAsset.nonEmptyString(rootDoc["variants"]) else { return nil }
        if let env = readEnvelope(Self.keyVariants), env.hash == hash { return env.data }
        if let fresh = await fetchJSON(base: dataOrigin, Self.variantIndexPath(hash), hash: hash, negativeCache: true, validate: { Self.isValidVariantIndex($0) }) {
            writeEnvelope(Self.keyVariants, hash: hash, data: fresh)
            return fresh
        }
        return readEnvelope(Self.keyVariants)?.data
    }

    private func variantManifest(stickerId: String, root rootDoc: [String: Any]) async -> [String: Any]? {
        guard let index = await variantIndex(root: rootDoc),
              let entry = (index["stickers"] as? [String: Any])?[stickerId] as? [String: Any],
              let manifestHash = ToAsset.nonEmptyString(entry["manifest"]) else {
            return nil
        }
        let key = Self.keyVariantPrefix + stickerId
        if let env = readEnvelope(key), env.hash == manifestHash { return env.data }
        if let fresh = await fetchJSON(base: dataOrigin, Self.manifestPath(stickerId, manifestHash), hash: manifestHash, negativeCache: true, validate: { Self.isValidManifest($0) }) {
            writeEnvelope(key, hash: manifestHash, data: fresh)
            return fresh
        }
        return readEnvelope(key)?.data
    }

    // MARK: - Recent stickers (device-only, max 24, withdrawn filtered)

    public func recentIds() -> [String] {
        let withdrawn = withStateLock { withdrawnCache }
        return readRecentRaw().filter { !withdrawn.isWithdrawn($0) }
    }

    /// A language view records into its parent's list: the parent and every language view hear `.recent`.
    public func recordRecent(_ id: String) {
        if let p = parent { return p.recordRecent(id) }
        guard !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return }
        let withdrawn = withStateLock { withdrawnCache }
        guard !withdrawn.isWithdrawn(id) else { return }
        var next = [id]
        for existing in readRecentRaw() {
            if existing != id && !withdrawn.isWithdrawn(existing) {
                next.append(existing)
                if next.count >= Self.maxRecent { break }
            }
        }
        writeRecentRaw(next)
        notifySubscribers(.recent)
        for view in withStateLock({ Array(langClients.values) }) { view.notifySubscribers(.recent) }
    }

    /// The recent tab: thumbnails straight from the base rows (input B — no pack details, works offline).
    /// The picker turns the chosen one into a full Asset with `get`.
    public func recentStickers() async -> [Asset] {
        await ready()
        let ids = recentIds()
        guard !ids.isEmpty, let rootDoc = await useData(), let index = await baseIndex(root: rootDoc) else { return [] }
        let langFile = await languageFile(root: rootDoc, allowFetch: false)
        let filesBase = dataOrigin
        return ids.compactMap { id in
            guard let row = index.rowById[id] else { return nil }
            return ToAsset.fromBaseRow(row: row, packRow: index.packBySlug[ToAsset.packOfSticker(id)], lang: langFile, origin: filesBase, site: site)
        }
    }

    // One list per device: a language view reads and writes its parent's.
    private func readRecentRaw() -> [String] {
        if let p = parent { return p.readRecentRaw() }
        if let env = withStateLock({ memoryJson[Self.keyRecent] }),
           let arr = env.data["ids"] as? [String] {
            return arr
        }
        if let raw = storage?.get(Self.keyRecent),
           let arr = parseJSONArray(raw) as? [String] {
            return arr
        }
        return []
    }

    private func writeRecentRaw(_ ids: [String]) {
        if let p = parent { return p.writeRecentRaw(ids) }
        let now = nowMs()
        withStateLock {
            memoPutLocked(Self.keyRecent, Envelope(hash: nil, at: now, data: ["ids": ids]))
        }
        if let data = try? JSONSerialization.data(withJSONObject: ids),
           let str = String(data: data, encoding: .utf8) {
            storage?.set(Self.keyRecent, value: str)
        }
    }

    // MARK: - Media cache (memory LRU 200 + disk LRU 64MB)

    /// Verifies `data` decodes as an image with at least 1 frame so corrupt or HTML responses are never cached.
    static func isValidImageData(_ data: Data) -> Bool {
        guard !data.isEmpty else { return false }
        #if canImport(ImageIO)
        guard let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            return false
        }
        return CGImageSourceGetCount(source) >= 1
        #else
        return true
        #endif
    }

    /// Memory-only when called on the main thread (never runs SHA-256 or disk I/O on the UI thread);
    /// off the main thread checks memory then disk LRU (evicting corrupt bytes).
    public func cachedMediaData(url: String) -> Data? {
        if let mem = memoryMedia.get(url) {
            return mem
        }
        if Thread.isMainThread {
            return nil
        }
        if let disk = diskMedia?.get(url) {
            if Self.isValidImageData(disk) {
                memoryMedia.put(url, value: disk)
                return disk
            }
            diskMedia?.delete(url)
        }
        return nil
    }

    /// Picture bytes (immutable addresses, never revalidated). Disk reads and image validation run off the main thread.
    /// Undecodable bodies (e.g. captive portal HTML 200) are rejected, never cached, and any prior cached entry for
    /// that URL is deleted. After a 429 the origin's picture requests pause for `Retry-After` (CACHE.md §3.8).
    public func loadMediaData(url: String) async throws -> Data {
        if let mem = memoryMedia.get(url) {
            return mem
        }
        guard let parsedURL = URL(string: url) else {
            throw KwayriError.invalidResponse("Invalid media URL: \(url)")
        }

        let task: Task<Data, Error> = withStateLock {
            if let existing = inFlightMedia[url] {
                return existing
            }
            let created = Task.detached(priority: .userInitiated) { [weak self] () throws -> Data in
                guard let self else { throw CancellationError() }
                defer {
                    self.withStateLock { _ = self.inFlightMedia.removeValue(forKey: url) }
                }
                if let disk = self.diskMedia?.get(url) {
                    if Self.isValidImageData(disk) {
                        self.memoryMedia.put(url, value: disk)
                        return disk
                    }
                    self.diskMedia?.delete(url)
                }
                let pausedUntil = self.withStateLock { self.mediaPausedUntil }
                // A pause reaching further than any Retry-After we accept means the clock moved: ignore it.
                if self.nowMs() < pausedUntil && pausedUntil - self.nowMs() <= Self.maxRetryAfter * 1000 {
                    throw KwayriError.rateLimited(retryAfter: Int(((pausedUntil - self.nowMs()) / 1000).rounded(.up)))
                }
                let transport = self.transport
                let resp = try await Deadline.run(seconds: Self.mediaTimeout) {
                    try await transport.get(url: parsedURL, headers: [:])
                }
                if resp.statusCode == 429 {
                    let wait = min(Self.retryAfterSeconds(resp.headers) ?? Self.mediaPauseDefault, Self.maxRetryAfter)
                    self.withStateLock { self.mediaPausedUntil = self.nowMs() + wait * 1000 }
                    throw KwayriError.rateLimited(retryAfter: Int(wait))
                }
                guard (200..<300).contains(resp.statusCode), !resp.body.isEmpty else {
                    throw KwayriError.network("HTTP \(resp.statusCode) loading media \(url)")
                }
                guard Self.isValidImageData(resp.body) else {
                    self.memoryMedia.remove(url)
                    self.diskMedia?.delete(url)
                    throw KwayriError.invalidResponse("Undecodable image response for \(url)")
                }
                self.diskMedia?.put(url, data: resp.body)
                self.memoryMedia.put(url, value: resp.body)
                return resp.body
            }
            inFlightMedia[url] = created
            return created
        }
        return try await task.value
    }

    // MARK: - Catalog check (CACHE.md §3)

    /// Starts a catalog check in the background now (unless the origin asked to wait with 429).
    public func triggerBackgroundRefresh() {
        Task {
            await self.ready()
            guard !self.isRateLimited() else { return }
            _ = self.startCheck()
        }
    }

    /// Checks the catalog now, clearing automatic retry cooldowns (root + failed files), unless the origin asked to wait with 429. `true` when anything changed.
    @discardableResult
    public func refresh() async -> Bool {
        await ready()
        let blocked = withStateLock { () -> Bool in
            let now = nowMs()
            if now < rateLimitedUntil && rateLimitedUntil - now <= Self.maxRetryAfter * 1000 {
                return true
            }
            nextAttemptAt = 0
            failedUntil.removeAll()
            return false
        }
        guard !blocked else { return false }
        return await startCheck().value
    }

    private func isRateLimited() -> Bool {
        let now = nowMs()
        return withStateLock { now < rateLimitedUntil && rateLimitedUntil - now <= Self.maxRetryAfter * 1000 }
    }

    /// Due for a check (CACHE.md §3.1–3.2): no root yet (right away after a network failure), or the last
    /// successful check is older than the interval + jitter (or in the future — the clock went back).
    private func isDue(ignoringSchedule: Bool = false) -> Bool {
        let now = nowMs()
        let interval = max(config.refreshInterval, 0) * 1000 * (1 + jitter)
        return withStateLock {
            if now < rateLimitedUntil && rateLimitedUntil - now <= Self.maxRetryAfter * 1000 { return false }
            // A wait that reaches further than any we would set means the clock moved: ignore it.
            let waiting = now < nextAttemptAt && nextAttemptAt - now <= max(interval, Self.failureRetry * 1000)
            if root == nil || authError != nil { return !waiting }
            if waiting { return false }
            if ignoringSchedule { return true }
            let elapsed = now - lastCheckAt
            return elapsed < 0 || elapsed >= interval
        }
    }

    private func ensureAppConfigured() throws {
        guard appId == nil else { return }
        if !isDevMode {
            throw KwayriError.appIdRequired
        }
        let shouldWarn = withStateLock { () -> Bool in
            defer { warnedDevNoAppId = true }
            return !warnedDevNoAppId
        }
        if shouldWarn {
            logger("[kwayri] dev mode (no appId). Register at https://platform.kwayri.ai/console before release.")
        }
    }

    /// Marks data as used in this run and returns the root to read from: the held one (checking in the background
    /// when due), or — when there is none yet — the result of a check now.
    private func useData() async -> [String: Any]? {
        if appId == nil {
            guard isDevMode else { return nil }
            let shouldWarn = withStateLock { () -> Bool in
                defer { warnedDevNoAppId = true }
                return !warnedDevNoAppId
            }
            if shouldWarn {
                logger("[kwayri] dev mode (no appId). Register at https://platform.kwayri.ai/console before release.")
            }
        }
        await ready()
        let (held, curAuthErr) = withStateLock { () -> ([String: Any]?, KwayriError?) in
            dataUsed = true
            return (root, authError)
        }
        if let held, curAuthErr == nil {
            if isDue() { _ = startCheck() }
            return held
        }
        if isDue() {
            _ = await startCheck().value
        }
        return withStateLock { authError == nil ? root : nil }
    }

    /// 받지 못한 데이터를 오류로 바꾸는 한 곳. 부른 쪽이 취소했으면(fetchJSON은 취소되면 요청하지 않고 nil) 오프라인 오류가 아니라 CancellationError다.
    private static func unavailable(_ message: String) throws -> KwayriError {
        try Task.checkCancellation()
        return KwayriError.network(message)
    }

    private func requireRoot() async throws -> [String: Any] {
        try ensureAppConfigured()
        guard let rootDoc = await useData() else {
            if let authErr = withStateLock({ authError }) {
                throw authErr
            }
            throw try Self.unavailable("[kwayri] sticker data is not available yet (offline on first run)")
        }
        return rootDoc
    }

    private func requireBaseIndex() async throws -> ([String: Any], BaseIndex) {
        let rootDoc = try await requireRoot()
        guard let index = await baseIndex(root: rootDoc) else {
            throw try Self.unavailable("[kwayri] sticker data is not available yet (offline on first run)")
        }
        return (rootDoc, index)
    }

    /// The language chain for per-language labels: app/device language → first subtag → en → ko, on the root list.
    private func labelChain(_ rootDoc: [String: Any]) -> [String] {
        let current = withStateLock { currentLang }
        return LocaleChain.buildChain(current, list: Self.languageList(rootDoc))
    }

    /// A pack missing from the base is checked against a fresh root right away — at most once per 10 minutes
    /// (CACHE.md §3.1), and not while the origin asked to wait (429). `true` when a check ran.
    private func recheckForUnknownPack() async -> Bool {
        let now = nowMs()
        let go = withStateLock { () -> Bool in
            let window = Self.unknownPackRecheck * 1000
            let sinceAsk = now - lastUnknownPackCheck
            let sinceCheck = now - lastCheckAt
            guard sinceAsk < 0 || sinceAsk >= window, sinceCheck < 0 || sinceCheck > window else { return false }
            lastUnknownPackCheck = now
            return true
        }
        guard go, isDue(ignoringSchedule: true) else { return false }
        _ = await startCheck().value
        return true
    }

    /// Test hook: a catalog check is running.
    var isCheckInFlight: Bool { withStateLock { inFlightCheck != nil } }

    private func startCheck() -> Task<Bool, Never> {
        withStateLock {
            if let existing = inFlightCheck {
                return existing
            }
            let task = Task<Bool, Never> {
                let changed = await self.performCheck()
                self.withStateLock { self.inFlightCheck = nil }
                return changed
            }
            inFlightCheck = task
            return task
        }
    }

    /// One "next attempt" time for every automatic entry point (data use, foreground, unknown pack); only
    /// `refresh()` skips it. An ordinary failure waits 10 seconds while nothing was ever received (first install),
    /// then an hour; 429 waits for `Retry-After`.
    private func recordFailure(seconds: TimeInterval, rateLimited: Bool, firstInstallShort: Bool) {
        let now = nowMs()
        withStateLock {
            let wait = (firstInstallShort && root == nil) ? Self.firstInstallRetry : seconds
            nextAttemptAt = now + wait * 1000
            if rateLimited { rateLimitedUntil = now + seconds * 1000 }
        }
    }

    private func performCheck() async -> Bool {
        let (held, etag) = withStateLock { (root, rootEtag) }
        var headers: [String: String] = [:]
        if held != nil, let etag { headers["If-None-Match"] = etag }
        let response = await request(base: origin, rootRequestPath, headers: headers, timeout: rootTimeout)
        switch response {
        case .failed(let status, let respHeaders, let errBody):
            if status == 403 {
                let err = Self.parseAppGateError(errBody)
                withStateLock { authError = err }
                recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
            } else if status == 429 {
                let wait = min(Self.retryAfterSeconds(respHeaders) ?? Self.failureRetry, Self.maxRetryAfter)
                recordFailure(seconds: wait, rateLimited: true, firstInstallShort: false)
            } else {
                recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
            }
            return false
        case .notModified(let respHeaders):
            withStateLock { authError = nil }
            guard let held else {
                recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
                return false
            }
            return await swapIn(newRoot: held, etag: Self.header(respHeaders, "etag") ?? etag)
        case .ok(let body, let respHeaders):
            guard let obj = parseJSONObject(body) else {
                recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
                return false
            }
            guard Self.isValidRoot(obj) else {
                if obj["v"] != nil && ToAsset.intValue(obj["v"]) != Self.deliveryFormat {
                    // Not a format-2 root at the format-2 address (CACHE.md §2.1): a newer format has its own root path, so
                    // this is a bad deploy. Keep the last good data, warn once, and check again on the normal schedule.
                    let warn = withStateLock { () -> Bool in
                        defer { warnedUnsupported = true }
                        return !warnedUnsupported
                    }
                    if warn {
                        logger("[kwayri] \(Self.rootPath) v=\(obj["v"].map { "\($0)" } ?? "nil") is not delivery format \(Self.deliveryFormat); staying on cached data until the root is fixed")
                    }
                    recordFailure(seconds: max(config.refreshInterval, Self.failureRetry), rateLimited: false, firstInstallShort: false)
                } else {
                    recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
                }
                return false
            }
            return await swapIn(newRoot: obj, etag: Self.header(respHeaders, "etag"))
        }
    }

    private enum Job: Sendable {
        case base(String)
        case withdrawn(String)
        case lang(String, String)
        case variantIndex(String)
        case pack(String, String)
        case manifest(String, String)

        var key: String {
            switch self {
            case .base: return KwayriClient.keyBase
            case .withdrawn: return KwayriClient.keyWithdrawn
            case .lang(let code, _): return KwayriClient.keyLangPrefix + code
            case .variantIndex: return KwayriClient.keyVariants
            case .pack(let slug, _): return KwayriClient.keyPackPrefix + slug
            case .manifest(let sid, _): return KwayriClient.keyVariantPrefix + sid
            }
        }

        var hash: String {
            switch self {
            case .base(let h), .withdrawn(let h), .variantIndex(let h): return h
            case .lang(_, let h), .pack(_, let h), .manifest(_, let h): return h
            }
        }
    }

    /// All or nothing: `nil` when any job fails.
    private func runJobs(_ jobs: [Job], base: String) async -> [(Job, JSONBox)]? {
        let got = await runJobsTolerant(jobs, base: base)
        return got.count == jobs.count ? got : nil
    }

    /// Runs the jobs in parallel and returns the ones that succeeded.
    private func runJobsTolerant(_ jobs: [Job], base: String) async -> [(Job, JSONBox)] {
        guard !jobs.isEmpty else { return [] }
        return await withTaskGroup(of: (Job, JSONBox?).self) { group in
            for job in jobs {
                group.addTask {
                    let value: [String: Any]?
                    switch job {
                    case .base(let h):
                        value = await self.fetchJSON(base: base, Self.basePath(h), hash: h, negativeCache: false, validate: { Self.isValidBase($0) })
                    case .withdrawn(let h):
                        value = await self.fetchJSON(base: base, "data/withdrawn.json?v=\(LocaleChain.encodeURIComponent(h))", hash: h, negativeCache: false, validate: { Self.isValidWithdrawn($0) })
                    case .lang(let code, let h):
                        value = await self.fetchJSON(base: base, Self.langPath(code, h), hash: h, negativeCache: false) { Self.isValidLang($0, code) }
                    case .variantIndex(let h):
                        value = await self.fetchJSON(base: base, Self.variantIndexPath(h), hash: h, negativeCache: false, validate: { Self.isValidVariantIndex($0) })
                    case .pack(let slug, let h):
                        value = await self.fetchJSON(base: base, Self.packPath(slug, h), hash: h, negativeCache: false) { Self.isValidPack($0, slug) }
                    case .manifest(let sid, let h):
                        value = await self.fetchJSON(base: base, Self.manifestPath(sid, h), hash: h, negativeCache: false, validate: { Self.isValidManifest($0) })
                    }
                    return (job, value.map { JSONBox(value: $0) })
                }
            }
            var out: [(Job, JSONBox)] = []
            for await (job, box) in group {
                if let box { out.append((job, box)) }
            }
            return out
        }
    }

    /// Swap in a root as one unit (CACHE.md §3.4): fetch and verify every changed file this device holds, store
    /// them, and store the root (+ETag, check time) last. If anything fails, nothing changes and the old root stays.
    private func swapIn(newRoot: [String: Any], etag: String?) async -> Bool {
        let oldBase = readEnvelope(Self.keyBase)
        let oldIndex = readEnvelope(Self.keyVariants)
        let langs = (newRoot["langs"] as? [String: Any]) ?? [:]
        let list = Self.languageList(newRoot)
        let nextLang = withStateLock { Self.pickLanguage(appLang: appLang, device: deviceLanguages(), list: list) }
        let filesBase = Self.filesOrigin(newRoot, fallback: origin)
        let usedLang = withStateLock { langInUse }

        // Needed before the switch: base and withdrawn — and, only on a device that holds a language file (search,
        // picker), one language file of the chain. A device that only draws never downloads one.
        var phase1: [Job] = []
        guard let baseHash = ToAsset.nonEmptyString(newRoot["base"]) else { return false }
        if oldBase?.hash != baseHash { phase1.append(.base(baseHash)) }
        if let wh = ToAsset.nonEmptyString(newRoot["withdrawn"]), readEnvelope(Self.keyWithdrawn)?.hash != wh {
            phase1.append(.withdrawn(wh))
        }
        guard let got1 = await runJobs(phase1, base: filesBase) else {
            recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
            return false
        }
        var fetched: [String: (Job, [String: Any])] = [:]
        for (job, box) in got1 { fetched[job.key] = (job, box.value) }

        var knownLangCodes = Set(LocaleChain.supportedLocales).union(langs.keys)
        knownLangCodes.formUnion(withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyLangPrefix) }.map { String($0.dropFirst(Self.keyLangPrefix.count)) } })
        if let usedLang { knownLangCodes.insert(usedLang) }
        let heldLangs = knownLangCodes.filter { code in
            let key = Self.keyLangPrefix + code
            return withStateLock({ memoryJson[key] != nil }) || storageHas(key)
        }
        var chosenLang: String?
        if usedLang != nil || !heldLangs.isEmpty {
            for code in LocaleChain.buildChain(nextLang, list: list) {
                guard let lh = langs[code] as? String else { continue }
                let key = Self.keyLangPrefix + code
                if readEnvelope(key)?.hash == lh {
                    chosenLang = code
                    break
                }
                if let got = await runJobs([.lang(code, lh)], base: filesBase)?.first {
                    fetched[key] = (got.0, got.1.value)
                    chosenLang = code
                    break
                }
                // The preferred language fails while an older copy is held: keep the whole last good set and retry
                // later, rather than move the app to another language. Only a device without it moves down the chain.
                if heldLangs.contains(code) { break }
            }
            if chosenLang == nil {
                recordFailure(seconds: Self.failureRetry, rateLimited: false, firstInstallShort: true)
                return false
            }
        }

        // Pack details and variants this device holds follow in the same pass but may fail alone: they keep the
        // last good copy (its hash no longer matches, so the next read fetches it again).
        let newIndexHash = ToAsset.nonEmptyString(newRoot["variants"])
        if let oldIndex, let newIndexHash, oldIndex.hash != newIndexHash,
           let got = await runJobs([.variantIndex(newIndexHash)], base: filesBase)?.first {
            fetched[Self.keyVariants] = (got.0, got.1.value)
        }

        // Phase 2: held pack details and variant manifests that the new base / index point elsewhere.
        guard let newBase = fetched[Self.keyBase]?.1 ?? oldBase?.data else { return false }
        var phase2: [Job] = []
        var dropPacks: [String] = []
        var details: [String: String] = [:]
        for row in (newBase["packs"] as? [[String: Any]]) ?? [] {
            if let slug = row["slug"] as? String, let detail = ToAsset.nonEmptyString(row["detail"]) { details[slug] = detail }
        }
        var heldSlugs = Set<String>()
        for row in (oldBase?.data["packs"] as? [[String: Any]]) ?? [] {
            if let slug = row["slug"] as? String { heldSlugs.insert(slug) }
        }
        heldSlugs.formUnion(details.keys)
        heldSlugs.formUnion(withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyPackPrefix) }.map { String($0.dropFirst(Self.keyPackPrefix.count)) } })
        for slug in heldSlugs.sorted() {
            let key = Self.keyPackPrefix + slug
            guard withStateLock({ memoryJson[key] != nil }) || storageHas(key) else { continue }
            if let detail = details[slug] {
                if readEnvelope(key)?.hash != detail { phase2.append(.pack(slug, detail)) }
            } else {
                dropPacks.append(slug)
            }
        }
        var dropManifests: [String] = []
        var dropIndex = false
        if let oldIndex, newIndexHash == nil || fetched[Self.keyVariants] != nil || oldIndex.hash == newIndexHash {
            let newIndex = newIndexHash == nil ? nil : (fetched[Self.keyVariants]?.1 ?? oldIndex.data)
            if newIndex == nil { dropIndex = true }
            let newEntries = (newIndex?["stickers"] as? [String: Any]) ?? [:]
            var heldIds = Set(((oldIndex.data["stickers"] as? [String: Any]) ?? [:]).keys)
            heldIds.formUnion(withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyVariantPrefix) }.map { String($0.dropFirst(Self.keyVariantPrefix.count)) } })
            for sid in heldIds.sorted() {
                let key = Self.keyVariantPrefix + sid
                guard withStateLock({ memoryJson[key] != nil }) || storageHas(key) else { continue }
                if let m = ToAsset.nonEmptyString((newEntries[sid] as? [String: Any])?["manifest"]) {
                    if readEnvelope(key)?.hash != m { phase2.append(.manifest(sid, m)) }
                } else {
                    dropManifests.append(sid)
                }
            }
        }
        for (job, box) in await runJobsTolerant(phase2, base: filesBase) { fetched[job.key] = (job, box.value) }

        // Commit: files first, the root last.
        var stored = true
        var withdrawnDoc: [String: Any]?
        for (key, entry) in fetched {
            if case .withdrawn = entry.0 { withdrawnDoc = entry.1 }
            if !writeEnvelope(key, hash: entry.0.hash, data: entry.1) { stored = false }
        }
        for slug in dropPacks { deleteBundleAndMediaForPack(slug) }
        for sid in dropManifests { deleteEnvelope(Self.keyVariantPrefix + sid) }
        if dropIndex { deleteEnvelope(Self.keyVariants) }
        if let withdrawnDoc { applyWithdrawn(withdrawnDoc) }
        // Language files this device no longer uses leave it (when storage succeeded and not shared by derived lang clients).
        var droppedLangs = false
        if let chosenLang {
            if stored && !isDerivedLangClient {
                let keepDerived = withStateLock { Set(langClients.keys) }
                for code in heldLangs where code != chosenLang && !keepDerived.contains(code) {
                    deleteEnvelope(Self.keyLangPrefix + code)
                    droppedLangs = true
                }
            }
            withStateLock { langInUse = chosenLang }
        }

        let now = nowMs()
        let previous = withStateLock { () -> (String, Bool) in
            let previousLang = currentLang
            let rootChanged = !(root.map { NSDictionary(dictionary: $0).isEqual(to: newRoot) } ?? false)
            root = newRoot
            rootEtag = etag
            authError = nil
            lastCheckAt = now
            nextAttemptAt = 0
            rateLimitedUntil = 0
            currentLang = nextLang
            return (previousLang, rootChanged)
        }
        if stored {
            var wrapped: [String: Any] = ["h": NSNull(), "at": now, "data": newRoot, "checkedAt": now]
            if let etag { wrapped["etag"] = etag }
            if let str = serializeJSONObject(wrapped) { _ = persist(Self.keyRoot, value: str) }
            pruneLanguageFiles(root: newRoot)
        }
        let changed = !fetched.isEmpty || !dropPacks.isEmpty || !dropManifests.isEmpty || dropIndex || droppedLangs || previous.0 != nextLang
        if changed || previous.1 {
            notifySubscribers(.update)
        }
        return changed
    }

    // MARK: - Catalog files (read the held copy first; fetch when missing or pointed elsewhere)

    private func baseIndex(root rootDoc: [String: Any]) async -> BaseIndex? {
        let env: Envelope?
        if let hash = ToAsset.nonEmptyString(rootDoc["base"]) {
            if let cached = readEnvelope(Self.keyBase), cached.hash == hash {
                env = cached
            } else if let fresh = await fetchJSON(base: dataOrigin, Self.basePath(hash), hash: hash, negativeCache: true, validate: { Self.isValidBase($0) }) {
                writeEnvelope(Self.keyBase, hash: hash, data: fresh)
                env = Envelope(hash: hash, at: nowMs(), data: fresh)
            } else {
                env = readEnvelope(Self.keyBase)
            }
        } else {
            env = readEnvelope(Self.keyBase)
        }
        guard let env else { return nil }
        return parsedBase(env: env)
    }

    private func parsedBase(env: Envelope) -> BaseIndex {
        if let cached = withStateLock({ baseCache }), cached.hash == env.hash {
            return cached
        }
        let packs = (env.data["packs"] as? [[String: Any]]) ?? []
        let stickers = (env.data["stickers"] as? [[String: Any]]) ?? []
        var packBySlug: [String: [String: Any]] = [:]
        packBySlug.reserveCapacity(packs.count)
        for row in packs {
            if let slug = row["slug"] as? String, !slug.isEmpty {
                packBySlug[slug] = row
            }
        }
        var ids: [String] = []
        ids.reserveCapacity(stickers.count)
        var rowById: [String: [String: Any]] = [:]
        rowById.reserveCapacity(stickers.count)
        for row in stickers {
            guard let id = row["id"] as? String, !id.isEmpty else { continue }
            ids.append(id)
            rowById[id] = row
        }
        let built = BaseIndex(hash: env.hash, ids: ids, rowById: rowById, packBySlug: packBySlug, packs: packs, stickers: stickers)
        withStateLock { baseCache = built }
        return built
    }

    /// The pack detail (`nil` when the base has no such pack). Throws `network` only when it was never received.
    private func packDetail(slug: String, packRow: [String: Any]) async throws -> [String: Any]? {
        let key = Self.keyPackPrefix + slug
        guard let hash = ToAsset.nonEmptyString(packRow["detail"]) else { return readEnvelope(key)?.data }
        if let env = readEnvelope(key), env.hash == hash { return env.data }
        if let fresh = await fetchJSON(base: dataOrigin, Self.packPath(slug, hash), hash: hash, negativeCache: true, validate: { Self.isValidPack($0, slug) }) {
            writeEnvelope(key, hash: hash, data: fresh)
            return fresh
        }
        if let stale = readEnvelope(key) { return stale.data }
        throw try Self.unavailable("[kwayri] pack \(slug) is not available offline yet")
    }

    /// The one language file to use (CACHE.md §3.1): the first of the chain that the root lists.
    /// If it is not held yet, a held one answers (same language, then another of the chain, then the previous
    /// language) while it downloads in the background; with nothing held it is fetched along the chain.
    /// `nil` = no language file at all (titles fall back to the id, search finds nothing).
    private func languageFile(root rootDoc: [String: Any], allowFetch: Bool) async -> ToAsset.LangFile? {
        let langs = (rootDoc["langs"] as? [String: Any]) ?? [:]
        let list = Self.languageList(rootDoc)
        let current = withStateLock { currentLang }
        let candidates = LocaleChain.buildChain(current, list: list).filter { langs[$0] is String }

        if let first = candidates.first, let env = readEnvelope(Self.keyLangPrefix + first), env.hash == langs[first] as? String,
           let file = parsedLang(key: Self.keyLangPrefix + first, env: env) {
            withStateLock { langInUse = first }
            return file
        }

        // Until the wanted file arrives (offline after a language change, say), any held language file answers:
        // the chain first, then the previous one, then whatever else this device kept.
        var heldOptions = candidates
        if let previous = withStateLock({ langInUse }), !heldOptions.contains(previous) { heldOptions.append(previous) }
        for code in list where !heldOptions.contains(code) { heldOptions.append(code) }
        for code in heldOptions {
            let key = Self.keyLangPrefix + code
            if let env = readEnvelope(key), let file = parsedLang(key: key, env: env) {
                withStateLock { langInUse = code }
                if allowFetch { upgradeLanguageInBackground(candidates: candidates, langs: langs, serving: code) }
                return file
            }
        }
        guard allowFetch else { return nil }
        for code in candidates {
            guard let hash = langs[code] as? String else { continue }
            if let fresh = await fetchJSON(base: dataOrigin, Self.langPath(code, hash), hash: hash, negativeCache: true, validate: { Self.isValidLang($0, code) }) {
                let key = Self.keyLangPrefix + code
                writeEnvelope(key, hash: hash, data: fresh)
                withStateLock { langInUse = code }
                dropOtherLanguageFiles(keep: code, root: rootDoc)
                return parsedLang(key: key, env: Envelope(hash: hash, at: nowMs(), data: fresh))
            }
        }
        return nil
    }

    private func upgradeLanguageInBackground(candidates: [String], langs: [String: Any], serving: String) {
        let start = withStateLock { () -> Bool in
            if inFlightLangUpgrade { return false }
            inFlightLangUpgrade = true
            return true
        }
        guard start else { return }
        Task {
            defer { self.withStateLock { self.inFlightLangUpgrade = false } }
            for code in candidates {
                guard let hash = langs[code] as? String else { continue }
                let key = Self.keyLangPrefix + code
                if let env = self.readEnvelope(key), env.hash == hash {
                    if code != serving { self.notifySubscribers(.update) }
                    return
                }
                if let fresh = await self.fetchJSON(base: self.dataOrigin, Self.langPath(code, hash), hash: hash, negativeCache: true, validate: { Self.isValidLang($0, code) }) {
                    self.writeEnvelope(key, hash: hash, data: fresh)
                    self.withStateLock { self.langInUse = code }
                    self.dropOtherLanguageFiles(keep: code, root: nil)
                    self.notifySubscribers(.update)
                    return
                }
                // Keep the existing language file intact when upgrading the served/held language fails once;
                // never fall through to English and delete the user's language file.
                if code == serving || self.readEnvelope(key) != nil {
                    return
                }
            }
        }
    }

    private func parsedLang(key: String, env: Envelope) -> ToAsset.LangFile? {
        if let cached = withStateLock({ langCache }), cached.key == key, cached.hash == env.hash {
            return cached.file
        }
        guard let file = ToAsset.LangFile(json: env.data) else { return nil }
        withStateLock { langCache = (key, env.hash, file) }
        return file
    }

    // MARK: - Network

    private enum Fetched {
        case ok(Data, [String: String])
        case notModified([String: String])
        case failed(Int?, [String: String], Data)
    }

    private static func parseAppGateError(_ body: Data) -> KwayriError {
        let code = ((try? JSONSerialization.jsonObject(with: body)) as? [String: Any])?["error"] as? String ?? ""
        switch code {
        case "APP_SUSPENDED": return .appSuspended
        case "APP_ORIGIN_DENIED": return .appOriginDenied
        default: return .appIdInvalid
        }
    }

    private func request(base: String, _ path: String, headers: [String: String], timeout: TimeInterval) async -> Fetched {
        guard let url = URL(string: "\(base)/\(path)") else { return .failed(nil, [:], Data()) }
        let transport = self.transport
        do {
            let resp = try await Deadline.run(seconds: timeout) {
                try await transport.get(url: url, headers: headers)
            }
            if resp.statusCode == 304 { return .notModified(resp.headers) }
            if (200..<300).contains(resp.statusCode) { return .ok(resp.body, resp.headers) }
            return .failed(resp.statusCode, resp.headers, resp.body)
        } catch {
            return .failed(nil, [:], Data())
        }
    }

    /// GET + checks (CACHE.md §3.5): the SHA-256 of the bytes starts with the hash in the name, and the shape fits.
    /// One request per path at a time; with `negativeCache` a failed path is not asked again for a minute.
    private func fetchJSON(
        base: String,
        _ path: String,
        hash: String?,
        negativeCache: Bool,
        validate: @escaping @Sendable ([String: Any]) -> Bool
    ) async -> [String: Any]? {
        // 요청이 실제로 나가는 한 곳: 부른 쪽이 이미 취소됐으면 새 요청을 띄우지 않는다(이미 떠 있는 같은 요청은 다른 호출자를 위해 그대로 둔다).
        if Task.isCancelled { return nil }
        let now = nowMs()
        let flight = "\(base)/\(path)"
        let task: Task<JSONBox?, Never>? = withStateLock {
            if negativeCache, let until = failedUntil[flight], now < until, until - now <= Self.negativeCache * 1000 {
                return nil
            }
            if let existing = inFlightJSON[flight] { return existing }
            let created = Task<JSONBox?, Never> {
                let result = await self.fetchAndVerify(base: base, path, hash: hash, validate: validate)
                self.withStateLock {
                    self.inFlightJSON.removeValue(forKey: flight)
                    if result == nil {
                        self.failedUntil[flight] = self.nowMs() + Self.negativeCache * 1000
                    } else {
                        self.failedUntil.removeValue(forKey: flight)
                    }
                }
                return result
            }
            inFlightJSON[flight] = created
            return created
        }
        return await task?.value?.value
    }

    private func fetchAndVerify(base: String, _ path: String, hash: String?, validate: ([String: Any]) -> Bool) async -> JSONBox? {
        guard case .ok(let body, _) = await request(base: base, path, headers: [:], timeout: max(config.requestTimeout, 0.05)) else {
            return nil
        }
        if let hash {
            guard String(kwayriSHA256Hex(body).prefix(16)) == hash.lowercased() else { return nil }
        }
        guard let obj = parseJSONObject(body), validate(obj) else { return nil }
        return JSONBox(value: obj)
    }

    // MARK: - Withdrawn (CACHE.md §4)

    private func applyWithdrawn(_ doc: [String: Any]) {
        let parsed = parseWithdrawn(doc)
        withStateLock { withdrawnCache = parsed }

        for slug in parsed.packs {
            deleteBundleAndMediaForPack(slug)
        }

        if !parsed.stickers.isEmpty {
            var urls = Set<String>()
            for sid in parsed.stickers {
                let slug = ToAsset.packOfSticker(sid)
                if let stickers = readEnvelope(Self.keyPackPrefix + slug)?.data["stickers"] as? [[String: Any]] {
                    for s in stickers where (s["id"] as? String) == sid {
                        collectMediaURLs(from: s, into: &urls)
                    }
                }
            }
            for row in (readEnvelope(Self.keyBase)?.data["stickers"] as? [[String: Any]]) ?? [] {
                guard let id = row["id"] as? String, parsed.stickers.contains(id) else { continue }
                if let u = KwayriMediaCode.mediaURL(row["t"] as? String, owner: id, origin: dataOrigin) { urls.insert(u) }
            }
            purgeMediaURLs(urls)
        }

        if !parsed.variants.isEmpty {
            var variantURLs = Set<String>()
            let keys = withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyVariantPrefix) } }
            for key in keys {
                let sid = String(key.dropFirst(Self.keyVariantPrefix.count))
                for raw in (readEnvelope(key)?.data["variants"] as? [[String: Any]]) ?? [] {
                    guard let vid = raw["id"] as? String, parsed.variants.contains(vid) else { continue }
                    let v = KwayriVariants.toVariant(raw: raw, stickerId: sid, origin: dataOrigin)
                    for file in [v.files.motion, v.files.once, v.files.sheet, v.files.poster].compactMap({ $0 }) {
                        variantURLs.insert(file.url)
                    }
                }
            }
            purgeMediaURLs(variantURLs)
        }

        let before = readRecentRaw()
        let after = before.filter { !parsed.isWithdrawn($0) }
        if after.count != before.count {
            writeRecentRaw(after)
        }
    }

    private func deleteBundleAndMediaForPack(_ slug: String) {
        let key = Self.keyPackPrefix + slug
        var urls = Set<String>()
        if let pack = readEnvelope(key)?.data {
            for s in (pack["stickers"] as? [[String: Any]]) ?? [] { collectMediaURLs(from: s, into: &urls) }
        }
        for row in (readEnvelope(Self.keyBase)?.data["packs"] as? [[String: Any]]) ?? [] where (row["slug"] as? String) == slug {
            if let cover = KwayriMediaCode.mediaURL(row["cover"] as? String, owner: slug, origin: dataOrigin) { urls.insert(cover) }
        }
        purgeMediaURLs(urls)
        deleteEnvelope(key)
    }

    private func collectMediaURLs(from sticker: [String: Any], into urls: inout Set<String>) {
        guard let id = sticker["id"] as? String else { return }
        for file in (sticker["files"] as? [Any]) ?? [] {
            if let f = ToAsset.fileOf(file, owner: id, origin: dataOrigin) { urls.insert(f.url) }
        }
    }

    private func purgeMediaURLs(_ urls: Set<String>) {
        for u in urls {
            memoryMedia.remove(u)
            diskMedia?.delete(u)
            if let parsed = URL(string: u) {
                urlTransport?.removeCachedResponse(for: parsed)
            }
        }
    }

    private func parseWithdrawn(_ doc: [String: Any]) -> SearchEngine.WithdrawnSet {
        SearchEngine.WithdrawnSet(
            stickers: Set(ToAsset.stringArray(doc["stickers"])),
            packs: Set(ToAsset.stringArray(doc["packs"])),
            variants: Set(ToAsset.stringArray(doc["variants"]))
        )
    }

    /// Where data files (everything but the root) and pictures live: the root's `files` when it is an https
    /// address, otherwise the client origin.
    var dataOrigin: String {
        let current = withStateLock { root }
        return Self.filesOrigin(current, fallback: origin)
    }

    static func filesOrigin(_ rootDoc: [String: Any]?, fallback: String) -> String {
        guard let raw = (rootDoc?["files"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              raw.lowercased().hasPrefix("https://"),
              let url = URL(string: raw), url.host != nil else {
            return fallback
        }
        return ToAsset.trimTrailingSlashes(raw)
    }

    /// Once the new language file is in, the other held language files leave the device.
    private func dropOtherLanguageFiles(keep: String, root rootDoc: [String: Any]?) {
        guard !isDerivedLangClient else { return }
        let keepDerived = withStateLock { Set(langClients.keys) }
        var codes = Set(LocaleChain.supportedLocales)
        codes.formUnion(((rootDoc ?? withStateLock { root })?["langs"] as? [String: Any])?.keys.map { $0 } ?? [])
        codes.formUnion(withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyLangPrefix) }.map { String($0.dropFirst(Self.keyLangPrefix.count)) } })
        for code in codes where code != keep && !keepDerived.contains(code) {
            let key = Self.keyLangPrefix + code
            if withStateLock({ memoryJson[key] != nil }) || storageHas(key) { deleteEnvelope(key) }
        }
    }

    /// Language files of languages the root no longer lists are dropped (the chain moved on).
    private func pruneLanguageFiles(root rootDoc: [String: Any]) {
        let listed = (rootDoc["langs"] as? [String: Any]) ?? [:]
        guard !listed.isEmpty else { return }
        var known = Set(LocaleChain.supportedLocales)
        known.formUnion(withStateLock { memoryJson.keys.filter { $0.hasPrefix(Self.keyLangPrefix) }.map { String($0.dropFirst(Self.keyLangPrefix.count)) } })
        for code in known where listed[code] == nil {
            let key = Self.keyLangPrefix + code
            if withStateLock({ memoryJson[key] != nil }) || storageHas(key) {
                deleteEnvelope(key)
            }
        }
    }

    /// Memory JSON cache with an upper bound (least recently used out; storage still has it). Call under stateLock.
    private func memoPutLocked(_ key: String, _ env: Envelope) {
        memoryJson[key] = env
        if let i = memoryOrder.firstIndex(of: key) { memoryOrder.remove(at: i) }
        memoryOrder.append(key)
        while memoryOrder.count > Self.maxMemoryJSON {
            let oldest = memoryOrder.removeFirst()
            memoryJson.removeValue(forKey: oldest)
        }
    }

    private func memoGetLocked(_ key: String) -> Envelope? {
        guard let env = memoryJson[key] else { return nil }
        if let i = memoryOrder.firstIndex(of: key), i != memoryOrder.count - 1 {
            memoryOrder.remove(at: i)
            memoryOrder.append(key)
        }
        return env
    }

    // MARK: - Shapes and paths

    static func isValidRoot(_ o: [String: Any]) -> Bool {
        ToAsset.intValue(o["v"]) == deliveryFormat && !(o["v"] is Bool) && ToAsset.nonEmptyString(o["base"]) != nil
            && (o["langs"] == nil || o["langs"] is [String: Any])
    }

    static func isValidBase(_ o: [String: Any]) -> Bool {
        ToAsset.intValue(o["v"]) == deliveryFormat && o["packs"] is [Any] && o["stickers"] is [Any]
    }

    static func isValidLang(_ o: [String: Any], _ code: String) -> Bool {
        ToAsset.intValue(o["v"]) == deliveryFormat && (o["lang"] as? String) == code && o["stickers"] is [String: Any]
    }

    static func isValidPack(_ o: [String: Any], _ slug: String) -> Bool {
        ToAsset.intValue(o["v"]) == deliveryFormat && (o["slug"] as? String) == slug && o["stickers"] is [Any]
    }

    static func isValidWithdrawn(_ o: [String: Any]) -> Bool {
        for key in ["stickers", "packs", "variants"] where o[key] != nil && !(o[key] is [Any]) {
            return false
        }
        return true
    }

    static func isValidVariantIndex(_ o: [String: Any]) -> Bool {
        o["stickers"] is [String: Any]
    }

    static func isValidManifest(_ o: [String: Any]) -> Bool {
        o["variants"] is [Any]
    }

    static func basePath(_ h: String) -> String { "data/b.\(LocaleChain.encodeURIComponent(h)).json" }
    static func langPath(_ code: String, _ h: String) -> String {
        "data/l/\(LocaleChain.encodeURIComponent(code)).\(LocaleChain.encodeURIComponent(h)).json"
    }
    static func packPath(_ slug: String, _ h: String) -> String {
        "data/p/\(LocaleChain.encodeURIComponent(slug)).\(LocaleChain.encodeURIComponent(h)).json"
    }
    static func variantIndexPath(_ h: String) -> String { "data/variants/index.\(LocaleChain.encodeURIComponent(h)).json" }
    static func manifestPath(_ sid: String, _ h: String) -> String {
        "data/variants/\(LocaleChain.encodeURIComponent(sid))/\(LocaleChain.encodeURIComponent(h)).json"
    }

    static func packRow(_ base: [String: Any], _ slug: String) -> [String: Any]? {
        ((base["packs"] as? [[String: Any]]) ?? []).first(where: { ($0["slug"] as? String) == slug })
    }

    /// Catalog languages in a stable order: the built-in order first, then any newer ones (root `langs`).
    static func languageList(_ rootDoc: [String: Any]?) -> [String] {
        guard let langs = rootDoc?["langs"] as? [String: Any], !langs.isEmpty else { return LocaleChain.supportedLocales }
        let known = LocaleChain.supportedLocales.filter { langs[$0] != nil }
        let extra = langs.keys.filter { !LocaleChain.supportedLocales.contains($0) }.sorted()
        return known + extra
    }

    static func pickLanguage(appLang: String?, device: [String], list: [String]) -> String {
        LocaleChain.detectDeviceLocale((appLang.map { [$0] } ?? []) + device, list: list)
    }

    static func header(_ headers: [String: String], _ name: String) -> String? {
        let lower = name.lowercased()
        for (k, v) in headers where k.lowercased() == lower {
            let trimmed = v.trimmingCharacters(in: .whitespaces)
            return trimmed.isEmpty ? nil : trimmed
        }
        return nil
    }

    /// `Retry-After` as seconds (delta-seconds or an HTTP date).
    static func retryAfterSeconds(_ headers: [String: String]) -> TimeInterval? {
        guard let raw = header(headers, "retry-after") else { return nil }
        if let seconds = Double(raw), seconds >= 0 { return seconds }
        let formatter = DateFormatter()
        formatter.locale = Locale(identifier: "en_US_POSIX")
        formatter.timeZone = TimeZone(identifier: "GMT")
        formatter.dateFormat = "EEE, dd MMM yyyy HH:mm:ss zzz"
        if let date = formatter.date(from: raw) { return max(0, date.timeIntervalSinceNow) }
        return nil
    }

    static func doubleValue(_ any: Any?) -> Double? {
        if let d = any as? Double { return d }
        if let n = any as? NSNumber { return n.doubleValue }
        return nil
    }

    // MARK: - Envelope & JSON helpers

    private func nowMs() -> Double {
        clock().timeIntervalSince1970 * 1000
    }

    private func storageHas(_ key: String) -> Bool {
        guard let storage else { return false }
        if let checked = storage as? KwayriCheckedStorage { return checked.contains(key) }
        return storage.get(key) != nil
    }

    @discardableResult
    private func persist(_ key: String, value: String) -> Bool {
        guard let storage else { return false }
        if let checked = storage as? KwayriCheckedStorage { return checked.trySet(key, value: value) }
        storage.set(key, value: value)
        return true
    }

    private func readEnvelope(_ key: String) -> Envelope? {
        if let hit = withStateLock({ memoGetLocked(key) }) {
            return hit
        }
        guard let raw = storage?.get(key),
              let obj = parseJSONObject(raw),
              let data = obj["data"] as? [String: Any] else {
            return nil
        }
        let env = Envelope(hash: ToAsset.nonEmptyString(obj["h"]), at: Self.doubleValue(obj["at"]) ?? 0, data: data)
        withStateLock { memoPutLocked(key, env) }
        return env
    }

    /// Memory first (always), then one atomic storage write. `false` when the write failed — memory still answers.
    @discardableResult
    private func writeEnvelope(_ key: String, hash: String?, data: [String: Any]) -> Bool {
        let now = nowMs()
        withStateLock {
            memoPutLocked(key, Envelope(hash: hash, at: now, data: data))
            if key == Self.keyBase { baseCache = nil }
        }
        guard storage != nil else { return true }
        let wrapped: [String: Any] = ["h": hash ?? NSNull(), "at": now, "data": data]
        guard let str = serializeJSONObject(wrapped) else { return false }
        return persist(key, value: str)
    }

    private func deleteEnvelope(_ key: String) {
        withStateLock {
            memoryJson.removeValue(forKey: key)
            memoryOrder.removeAll { $0 == key }
            if key == Self.keyBase { baseCache = nil }
        }
        storage?.delete(key)
    }

    private func parseJSONObject(_ data: Data) -> [String: Any]? {
        (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
    }

    private func parseJSONObject(_ str: String) -> [String: Any]? {
        parseJSONObject(Data(str.utf8))
    }

    private func parseJSONArray(_ str: String) -> [Any]? {
        (try? JSONSerialization.jsonObject(with: Data(str.utf8))) as? [Any]
    }

    private func serializeJSONObject(_ obj: [String: Any]) -> String? {
        guard JSONSerialization.isValidJSONObject(obj),
              let data = try? JSONSerialization.data(withJSONObject: obj) else { return nil }
        return String(data: data, encoding: .utf8)
    }

    public func clearCache() {
        ensureLoaded()
        withStateLock {
            memoryJson.removeAll()
            memoryOrder.removeAll()
            root = nil
            rootEtag = nil
            lastCheckAt = 0
            nextAttemptAt = 0
            rateLimitedUntil = 0
            langInUse = nil
            baseCache = nil
            langCache = nil
            failedUntil.removeAll()
            mediaPausedUntil = 0
            withdrawnCache = SearchEngine.WithdrawnSet()
        }
        memoryMedia.clear()
        diskMedia?.clear()
        (storage as? FileKwayriStorage)?.clearAll()
        (storage as? PrefixKwayriStorage)?.clearIfFileBacked()
        urlTransport?.clearURLCache()
    }

    private func withStateLock<T>(_ body: () -> T) -> T {
        stateLock.lock()
        defer { stateLock.unlock() }
        return body()
    }
}

/// Runs `op` with a hard time limit that covers the whole response (CACHE.md §3.3), even if the transport ignores
/// cancellation. Cancelling the caller cancels the work.
enum Deadline {
    static func run<T: Sendable>(seconds: TimeInterval, _ op: @escaping @Sendable () async throws -> T) async throws -> T {
        try Task.checkCancellation() // 이미 취소됐으면 일(취소를 이어받지 않는 Task)을 만들지 않는다
        let gate = DeadlineGate<T>()
        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (cont: CheckedContinuation<T, Error>) in
                gate.install(cont)
                let work = Task {
                    do { gate.finish(.success(try await op())) } catch { gate.finish(.failure(error)) }
                }
                let nanos = UInt64(max(seconds, 0.001) * 1_000_000_000)
                let timer = Task {
                    try? await Task.sleep(nanoseconds: nanos)
                    gate.finish(.failure(KwayriError.network("[kwayri] request timed out after \(Int(seconds))s")))
                }
                gate.attach(work: work, timer: timer)
            }
        } onCancel: {
            gate.finish(.failure(CancellationError()))
        }
    }
}

final class DeadlineGate<T: Sendable>: @unchecked Sendable {
    private let lock = NSLock()
    private var continuation: CheckedContinuation<T, Error>?
    private var pending: Result<T, Error>?
    private var done = false
    private var work: Task<Void, Never>?
    private var timer: Task<Void, Never>?

    func install(_ cont: CheckedContinuation<T, Error>) {
        lock.lock()
        if let pending {
            self.pending = nil
            lock.unlock()
            cont.resume(with: pending)
            return
        }
        continuation = cont
        lock.unlock()
    }

    func attach(work: Task<Void, Never>, timer: Task<Void, Never>) {
        lock.lock()
        if done {
            lock.unlock()
            work.cancel()
            timer.cancel()
            return
        }
        self.work = work
        self.timer = timer
        lock.unlock()
    }

    func finish(_ result: Result<T, Error>) {
        lock.lock()
        if done {
            lock.unlock()
            return
        }
        done = true
        let cont = continuation
        continuation = nil
        if cont == nil { pending = result }
        let w = work
        let t = timer
        work = nil
        timer = nil
        lock.unlock()
        w?.cancel()
        t?.cancel()
        cont?.resume(with: result)
    }
}
