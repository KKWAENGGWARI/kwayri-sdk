import Foundation

public struct CollectionRef: Codable, Equatable, Hashable, Sendable {
    public let id: String
    public let name: String

    public init(id: String, name: String) {
        self.id = id
        self.name = name
    }
}

public struct AssetFile: Codable, Equatable, Hashable, Sendable {
    public let format: String
    public let w: Int
    public let h: Int
    public let bytes: Int64?
    public let url: String
    public let preset: String
    public let frames: Int?
    public let cols: Int?
    /// Sprite sheets only: absolute address of the frame table (JSON).
    public let json: String?

    public init(
        format: String,
        w: Int,
        h: Int,
        bytes: Int64?,
        url: String,
        preset: String,
        frames: Int? = nil,
        cols: Int? = nil,
        json: String? = nil
    ) {
        self.format = format
        self.w = w
        self.h = h
        self.bytes = bytes
        self.url = url
        self.preset = preset
        self.frames = frames
        self.cols = cols
        self.json = json
    }
}

public struct VariantCreator: Codable, Equatable, Hashable, Sendable {
    public let id: String
    public let handle: String?
    public let name: String?
    public let official: Bool

    public init(id: String, handle: String? = nil, name: String? = nil, official: Bool = false) {
        self.id = id
        self.handle = handle
        self.name = name
        self.official = official
    }

    enum CodingKeys: String, CodingKey {
        case id, handle, name, official
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        handle = try c.decodeIfPresent(String.self, forKey: .handle)
        name = try c.decodeIfPresent(String.self, forKey: .name)
        official = try c.decodeIfPresent(Bool.self, forKey: .official) ?? false
    }
}

public struct VariantFiles: Codable, Equatable, Hashable, Sendable {
    public let motion: AssetFile?
    public let once: AssetFile?
    public let sheet: AssetFile?
    public let poster: AssetFile?

    public init(
        motion: AssetFile?,
        once: AssetFile? = nil,
        sheet: AssetFile? = nil,
        poster: AssetFile? = nil
    ) {
        self.motion = motion
        self.once = once
        self.sheet = sheet
        self.poster = poster
    }
}

/// One animation variant of a sticker, created by Kwayri or a contributor (ASSET.md §6).
public struct Variant: Codable, Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let stickerId: String
    public let creatorId: String
    public let creator: VariantCreator
    public let frameCount: Int?
    public let fps: Double?
    public let frameDurationsMs: [Int]?
    public let durationMs: Int?
    public let score7d: Double
    public let publishedAt: Int64?
    public let files: VariantFiles

    public init(
        id: String,
        stickerId: String,
        creatorId: String,
        creator: VariantCreator? = nil,
        frameCount: Int? = nil,
        fps: Double? = nil,
        frameDurationsMs: [Int]? = nil,
        durationMs: Int? = nil,
        score7d: Double = 0,
        publishedAt: Int64? = nil,
        files: VariantFiles = VariantFiles(motion: nil)
    ) {
        self.id = id
        self.stickerId = stickerId
        self.creatorId = creatorId
        self.creator = creator ?? VariantCreator(id: creatorId)
        self.frameCount = frameCount
        self.fps = fps
        self.frameDurationsMs = frameDurationsMs
        self.durationMs = durationMs
        self.score7d = score7d
        self.publishedAt = publishedAt
        self.files = files
    }
}

/// Selection result emitted by `KwayriVariantPicker` and `KwayriVariantPickerView`.
/// `variantId == nil` represents the still (non-animated) image.
public struct VariantSelection: Equatable, Hashable, Sendable {
    public let stickerId: String
    public let variantId: String?

    public init(stickerId: String, variantId: String?) {
        self.stickerId = stickerId
        self.variantId = variantId
    }
}

/// Which motion to draw: `"off"` (still), `"best"`, `"random"`, or a saved `variantId`.
public enum KwayriAnimate: Equatable, Hashable, Sendable, ExpressibleByStringLiteral, ExpressibleByBooleanLiteral {
    case off
    case best
    case random
    case variant(String)

    public init(_ raw: String?) {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            self = .off
            return
        }
        switch trimmed {
        case "off":
            self = .off
        case "best":
            self = .best
        case "random":
            self = .random
        default:
            self = .variant(trimmed)
        }
    }

    public init(stringLiteral value: String) {
        self.init(value)
    }

    public init(booleanLiteral value: Bool) {
        self = value ? .best : .off
    }

    public var rawValue: String {
        switch self {
        case .off: return "off"
        case .best: return "best"
        case .random: return "random"
        case .variant(let id): return id
        }
    }

    public var isOff: Bool {
        if case .off = self { return true }
        return false
    }
}

/// When motion plays: `"visible"` (default), `"hover"` (pointer hover; tap fallback on touch), or `"press"`.
public enum KwayriTrigger: String, Equatable, Hashable, Sendable, ExpressibleByStringLiteral {
    case visible = "visible"
    case hover = "hover"
    case press = "press"

    public init(stringLiteral value: String) {
        self = KwayriTrigger(rawValue: value.trimmingCharacters(in: .whitespacesAndNewlines)) ?? .visible
    }
}

/// How many times motion plays: `"loop"` (default) or `1` / `"1"` (play once).
public enum KwayriRepeat: Equatable, Hashable, Sendable, ExpressibleByStringLiteral, ExpressibleByIntegerLiteral {
    case loop
    case once

    public init(stringLiteral value: String) {
        let trimmed = value.trimmingCharacters(in: .whitespacesAndNewlines)
        self = (trimmed == "1" || trimmed == "once") ? .once : .loop
    }

    public init(integerLiteral value: Int) {
        self = value == 1 ? .once : .loop
    }

    public var rawValue: String {
        switch self {
        case .loop: return "loop"
        case .once: return "1"
        }
    }

    public var isOnce: Bool {
        if case .once = self { return true }
        return false
    }
}

public struct Attribution: Codable, Equatable, Hashable, Sendable {
    public static let defaultText = "AI sticker by Kwayri"
    public static let defaultURL = "https://kwayri.ai"
    public static let defaultHTML = "<a href=\"https://kwayri.ai\">AI sticker by Kwayri</a>"
    public static let `default` = Attribution(text: defaultText, url: defaultURL, html: defaultHTML)

    public let text: String
    public let url: String
    public let html: String

    public init(text: String, url: String, html: String) {
        self.text = text
        self.url = url
        self.html = html
    }
}

public struct License: Codable, Equatable, Hashable, Sendable {
    public let code: String
    public let url: String

    public init(code: String = "kwayri-stickers", url: String) {
        self.code = code
        self.url = url
    }
}

public struct Credentials: Codable, Equatable, Hashable, Sendable {
    public let c2pa: Bool
    public let firstPublished: String?

    public init(c2pa: Bool = true, firstPublished: String?) {
        self.c2pa = c2pa
        self.firstPublished = firstPublished
    }
}

public struct AssetLinks: Codable, Equatable, Hashable, Sendable {
    public let page: String
    public let embed: String
    public let oembed: String

    public init(page: String, embed: String, oembed: String) {
        self.page = page
        self.embed = embed
        self.oembed = oembed
    }
}

public struct Asset: Codable, Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let kind: String
    public let collection: CollectionRef
    public let title: String
    public let keywords: [String]
    public let usage: String?
    public let lang: String
    public let animated: Bool
    public let files: [AssetFile]
    public let attribution: Attribution
    public let license: License
    public let credentials: Credentials
    public let links: AssetLinks
    public let variant: Variant?
    /// 움직임은 opt-in이다(ASSET.md §1): 이 스티커에 공식 움직임이 있어 `motion: "include"`로 받을 수 있으면 true.
    /// 주소는 담지 않는다. `animated`는 이 Asset의 `files`에 움직이는 파일이 실제로 들어 있는지다.
    public let motionAvailable: Bool

    public init(
        id: String,
        kind: String = "sticker",
        collection: CollectionRef,
        title: String,
        keywords: [String],
        usage: String?,
        lang: String,
        animated: Bool,
        files: [AssetFile],
        attribution: Attribution = .default,
        license: License,
        credentials: Credentials,
        links: AssetLinks,
        variant: Variant? = nil,
        motionAvailable: Bool = false
    ) {
        self.id = id
        self.kind = kind
        self.collection = collection
        self.title = title
        self.keywords = keywords
        self.usage = usage
        self.lang = lang
        self.animated = animated
        self.files = files
        self.attribution = attribution
        self.license = license
        self.credentials = credentials
        self.links = links
        self.variant = variant
        self.motionAvailable = motionAvailable
    }

    private enum CodingKeys: String, CodingKey {
        case id, kind, collection, title, keywords, usage, lang, animated, files, attribution, license, credentials, links, variant, motionAvailable
    }

    /// 앱이 저장해 둔 옛 Asset(JSON)에는 `motionAvailable`이 없다: 없으면 false로 읽는다.
    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        id = try c.decode(String.self, forKey: .id)
        kind = try c.decode(String.self, forKey: .kind)
        collection = try c.decode(CollectionRef.self, forKey: .collection)
        title = try c.decode(String.self, forKey: .title)
        keywords = try c.decode([String].self, forKey: .keywords)
        usage = try c.decodeIfPresent(String.self, forKey: .usage)
        lang = try c.decode(String.self, forKey: .lang)
        animated = try c.decode(Bool.self, forKey: .animated)
        files = try c.decode([AssetFile].self, forKey: .files)
        attribution = try c.decode(Attribution.self, forKey: .attribution)
        license = try c.decode(License.self, forKey: .license)
        credentials = try c.decode(Credentials.self, forKey: .credentials)
        links = try c.decode(AssetLinks.self, forKey: .links)
        variant = try c.decodeIfPresent(Variant.self, forKey: .variant)
        motionAvailable = try c.decodeIfPresent(Bool.self, forKey: .motionAvailable) ?? false
    }
}

/// `get`/`collection`의 `motion` 값(ASSET.md §1). 이 값을 줄 때만 공식 움직임 파일이 Asset에 들어간다(JS·API·MCP와 같은 값).
public enum KwayriMotion {
    public static let include = "include"
}

public struct CollectionSummary: Codable, Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let name: String
    public let summary: String?
    public let cover: String?
    public let count: Int
    public let animated: Bool
    public let publishedAt: String?

    public init(
        id: String,
        name: String,
        summary: String?,
        cover: String?,
        count: Int,
        animated: Bool,
        publishedAt: String?
    ) {
        self.id = id
        self.name = name
        self.summary = summary
        self.cover = cover
        self.count = count
        self.animated = animated
        self.publishedAt = publishedAt
    }
}

public struct CollectionDetail: Equatable, Sendable {
    public let collection: CollectionSummary
    public let stickers: [Asset]

    public init(collection: CollectionSummary, stickers: [Asset]) {
        self.collection = collection
        self.stickers = stickers
    }
}

public struct EmotionChip: Codable, Equatable, Hashable, Identifiable, Sendable {
    public let id: String
    public let label: String

    public init(id: String, label: String) {
        self.id = id
        self.label = label
    }
}

public struct SearchOptions: Equatable, Sendable {
    public var emotion: String?
    public var limit: Int
    public var offset: Int

    public init(emotion: String? = nil, limit: Int = 48, offset: Int = 0) {
        self.emotion = emotion
        self.limit = limit
        self.offset = offset
    }
}

/// Reason a `KwayriClient` subscription listener was notified (CACHE.md §3).
public enum KwayriChange: Equatable, Hashable, Sendable {
    /// Catalog, language, variants, or withdrawn list changed.
    case update
    /// Only the device-local recent sticker list changed.
    case recent
}

public enum KwayriError: Error, Equatable, LocalizedError, Sendable {
    case withdrawn(String)
    case network(String)
    case rateLimited(retryAfter: Int?)
    case apiError(code: String, status: Int)
    case invalidResponse(String)
    case appIdRequired
    case appIdInvalid
    case appSuspended
    case appOriginDenied

    public var errorDescription: String? {
        switch self {
        case .withdrawn(let id):
            return "[kwayri] sticker \(id) is no longer available"
        case .network(let msg):
            return msg
        case .rateLimited(let retry):
            if let retry {
                return "Rate limited (retry after \(retry)s)"
            }
            return "Rate limited"
        case .apiError(let code, let status):
            return "API error \(code) (HTTP \(status))"
        case .invalidResponse(let msg):
            return msg
        case .appIdRequired:
            return "[kwayri] appId is required in release builds. Register at https://platform.kwayri.ai/console"
        case .appIdInvalid:
            return "[kwayri] invalid appId. Register at https://platform.kwayri.ai/console"
        case .appSuspended:
            return "[kwayri] app suspended. Check https://platform.kwayri.ai/console"
        case .appOriginDenied:
            return "[kwayri] bundle ID not allowed for this appId. Update at https://platform.kwayri.ai/console"
        }
    }
}

public protocol KwayriStorage: Sendable {
    func get(_ key: String) -> String?
    func set(_ key: String, value: String)
    func delete(_ key: String)
}

public struct KwayriHTTPResponse: Sendable {
    public let statusCode: Int
    public let body: Data
    public let headers: [String: String]

    public init(statusCode: Int, body: Data, headers: [String: String] = [:]) {
        self.statusCode = statusCode
        self.body = body
        self.headers = headers
    }
}

public protocol KwayriHTTPTransport: Sendable {
    func get(url: URL, headers: [String: String]) async throws -> KwayriHTTPResponse
}

/// Opt-in popularity telemetry configuration (TELEMETRY.md).
/// Off by default; enabling allows anonymous pick/usage signals to contribute to popularity rankings.
public struct TelemetryConfig: Equatable, Hashable, Sendable {
    public var enabled: Bool
    public var project: String?
    public var endpoint: String?

    public init(enabled: Bool = false, project: String? = nil, endpoint: String? = nil) {
        self.enabled = enabled
        self.project = project
        self.endpoint = endpoint
    }
}

public enum TelemetrySignalType {
    public static let render = "render"
    public static let copy = "copy"
    public static let save = "save"
    public static let pick = "pick"
    public static let variantPick = "variant_pick"
}

public struct TelemetrySignalData: Equatable, Hashable, Sendable {
    public var stickerId: String?
    public var variantId: String?
    public var packId: String?
    public var lang: String?
    public var n: Int

    public init(
        stickerId: String? = nil,
        variantId: String? = nil,
        packId: String? = nil,
        lang: String? = nil,
        n: Int = 1
    ) {
        self.stickerId = stickerId
        self.variantId = variantId
        self.packId = packId
        self.lang = lang
        self.n = n
    }
}

public protocol KwayriTelemetry: Sendable {
    @discardableResult
    func record(type: String, data: TelemetrySignalData) -> Bool
    func flush()
    func setEnabled(_ enabled: Bool)
    func close()
}

public struct KwayriConfig: Sendable {
    public static let defaultOrigin = "https://stickers.kwayri.ai"
    public static let defaultAPIOrigin = "https://api.kwayri.ai/v1/stickers"
    public static let defaultDiskCacheBytes: Int64 = 64 * 1024 * 1024
    /// Catalog check interval (CACHE.md §3): once a day, plus a per-device 0–10% jitter.
    public static let defaultRefreshInterval: TimeInterval = 24 * 60 * 60
    /// Kept for source compatibility. Coming to the foreground uses the same `refreshInterval` rule (CACHE.md §3).
    public static let defaultForegroundRefreshInterval: TimeInterval = 24 * 60 * 60

    /// Language to use first (else the device's preferred languages), matched to the catalog's languages.
    public var lang: String?
    /// Data origin (`<origin>/data/…`, `<origin>/media/…`). A mirror or dev server may be used.
    public var origin: String
    /// Public site for `links.*` and `license.url`.
    public var site: String
    /// Project key. Reads use the same static delivery with or without a key (CACHE.md §5);
    /// the key only travels with opt-in usage signals.
    public var key: String?
    /// Server REST API origin (server-side integrations). The SDK does not read the catalog from it.
    public var apiOrigin: String
    public var cacheEnabled: Bool
    public var storage: KwayriStorage?
    public var maxMemoryImages: Int
    public var maxDiskMediaBytes: Int64
    public var refreshInterval: TimeInterval
    /// Ignored (kept for source compatibility): foreground checks follow `refreshInterval`.
    public var foregroundRefreshInterval: TimeInterval
    /// Time limit for one data request until its body has been read (the root check uses 8 seconds).
    public var requestTimeout: TimeInterval
    public var telemetry: TelemetryConfig
    /// Registered Kwayri App ID (`kw_app_...`) from https://platform.kwayri.ai/console (required in release builds).
    public var appId: String?
    /// Override debug/dev-mode detection (`true` allows running without `appId` with a console warning; `false` enforces `appId`).
    public var dev: Bool?

    public init(
        lang: String? = nil,
        origin: String = KwayriConfig.defaultOrigin,
        site: String = KwayriConfig.defaultOrigin,
        key: String? = nil,
        apiOrigin: String = KwayriConfig.defaultAPIOrigin,
        cacheEnabled: Bool = true,
        storage: KwayriStorage? = nil,
        maxMemoryImages: Int = 200,
        maxDiskMediaBytes: Int64 = KwayriConfig.defaultDiskCacheBytes,
        refreshInterval: TimeInterval = KwayriConfig.defaultRefreshInterval,
        foregroundRefreshInterval: TimeInterval = KwayriConfig.defaultForegroundRefreshInterval,
        requestTimeout: TimeInterval = 15,
        telemetry: TelemetryConfig = TelemetryConfig(),
        appId: String? = nil,
        dev: Bool? = nil
    ) {
        self.lang = lang
        self.origin = origin
        self.site = site
        self.key = key
        self.apiOrigin = apiOrigin
        self.cacheEnabled = cacheEnabled
        self.storage = storage
        self.maxMemoryImages = maxMemoryImages
        self.maxDiskMediaBytes = maxDiskMediaBytes
        self.refreshInterval = refreshInterval
        self.foregroundRefreshInterval = foregroundRefreshInterval
        self.requestTimeout = requestTimeout
        self.telemetry = telemetry
        self.appId = appId
        self.dev = dev
    }

    public init(
        lang: String? = nil,
        origin: String = KwayriConfig.defaultOrigin,
        site: String = KwayriConfig.defaultOrigin,
        key: String? = nil,
        apiOrigin: String = KwayriConfig.defaultAPIOrigin,
        cacheEnabled: Bool = true,
        storage: KwayriStorage? = nil,
        maxMemoryImages: Int = 200,
        maxDiskMediaBytes: Int64 = KwayriConfig.defaultDiskCacheBytes,
        refreshInterval: TimeInterval = KwayriConfig.defaultRefreshInterval,
        foregroundRefreshInterval: TimeInterval = KwayriConfig.defaultForegroundRefreshInterval,
        requestTimeout: TimeInterval = 15,
        telemetry: Bool,
        appId: String? = nil,
        dev: Bool? = nil
    ) {
        self.init(
            lang: lang,
            origin: origin,
            site: site,
            key: key,
            apiOrigin: apiOrigin,
            cacheEnabled: cacheEnabled,
            storage: storage,
            maxMemoryImages: maxMemoryImages,
            maxDiskMediaBytes: maxDiskMediaBytes,
            refreshInterval: refreshInterval,
            foregroundRefreshInterval: foregroundRefreshInterval,
            requestTimeout: requestTimeout,
            telemetry: TelemetryConfig(enabled: telemetry),
            appId: appId,
            dev: dev
        )
    }
}
