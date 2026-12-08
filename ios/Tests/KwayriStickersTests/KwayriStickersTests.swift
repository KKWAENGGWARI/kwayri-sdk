import XCTest
import CryptoKit
@testable import KwayriStickers

// MARK: - Shared helpers

final class LockedBox<T>: @unchecked Sendable {
    private let lock = NSLock()
    private var value: T

    init(_ initial: T) {
        self.value = initial
    }

    func withLock<R>(_ body: (inout T) -> R) -> R {
        lock.lock()
        defer { lock.unlock() }
        return body(&value)
    }

    var current: T { withLock { $0 } }
}

final class MemoryStorage: KwayriStorage, @unchecked Sendable {
    private let store = LockedBox<[String: String]>([:])

    func get(_ key: String) -> String? { store.withLock { $0[key] } }
    func set(_ key: String, value: String) { store.withLock { $0[key] = value } }
    func delete(_ key: String) { store.withLock { _ = $0.removeValue(forKey: key) } }
    var keys: [String] { store.withLock { Array($0.keys) } }
}

enum Paths {
    static let sdkRoot = URL(fileURLWithPath: #filePath)
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
        .deletingLastPathComponent()
    static let jsFixtures = sdkRoot.appendingPathComponent("js/test/fixtures", isDirectory: true)
    static let fixtureData = jsFixtures.appendingPathComponent("data", isDirectory: true)
    static let iosExpected = sdkRoot.appendingPathComponent("ios/Tests/fixtures/js-expected.json")
}

func sha16(_ data: Data) -> String {
    SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined().prefix(16).description
}

func jsonData(_ obj: Any) -> Data {
    try! JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])
}

func jsonObject(_ data: Data) -> [String: Any] {
    (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
}

/// A static origin serving the shared JS fixtures (`js/test/fixtures/data`), with failure injection.
final class FakeOrigin: KwayriHTTPTransport, @unchecked Sendable {
    struct Request {
        let path: String
        let query: String?
        let headers: [String: String]
    }

    struct State {
        var files: [String: Data] = [:]
        var requests: [Request] = []
        var offline = false
        var status: [String: Int] = [:]
        var responseHeaders: [String: [String: String]] = [:]
        var stall: Set<String> = []
        var corrupt: Set<String> = []
        var mediaBody: Data = (try? Data(contentsOf: Paths.jsFixtures.appendingPathComponent("media-still.webp")))
            ?? Data([0x52, 0x49, 0x46, 0x46, 0x10, 0x00, 0x00, 0x00, 0x57, 0x45, 0x42, 0x50])
        var mediaOverride: [String: Data] = [:]
        /// 이 머리로 시작하는 경로(변형 색인 포함)는 0.15초 늦게 답하고, 동시에 받은 수의 최대를 `slowPeak`에 남긴다.
        var slowPrefix: String?
        var slowLive = 0
        var slowPeak = 0
    }

    let state = LockedBox(State())
    let originURL: String

    init(origin: String = "https://stickers.test", loadFixtures: Bool = true) {
        self.originURL = origin
        if loadFixtures {
            var files: [String: Data] = [:]
            let base = Paths.fixtureData
            if let walker = FileManager.default.enumerator(at: base, includingPropertiesForKeys: [.isRegularFileKey]) {
                for case let url as URL in walker {
                    guard (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true else { continue }
                    let rel = url.standardizedFileURL.path.replacingOccurrences(of: base.standardizedFileURL.path, with: "")
                    files["/data" + rel] = try? Data(contentsOf: url)
                }
            }
            state.withLock { $0.files = files }
        }
    }

    func get(url: URL, headers: [String: String]) async throws -> KwayriHTTPResponse {
        let path = url.path
        let snap = state.withLock { s -> State in
            s.requests.append(Request(path: path, query: url.query, headers: headers))
            return s
        }
        if snap.offline { throw KwayriError.network("offline") }
        if let slow = snap.slowPrefix, path.hasPrefix(slow) {
            state.withLock { s in
                s.slowLive += 1
                s.slowPeak = max(s.slowPeak, s.slowLive)
            }
            try? await Task.sleep(nanoseconds: 150_000_000)
            state.withLock { $0.slowLive -= 1 }
        }
        if snap.stall.contains(path) {
            // The body never finishes (until cancelled).
            try await Task.sleep(nanoseconds: 600_000_000_000)
            throw CancellationError()
        }
        if let status = snap.status[path] {
            return KwayriHTTPResponse(statusCode: status, body: Data(), headers: snap.responseHeaders[path] ?? [:])
        }
        if path.hasPrefix("/media/") {
            let body = snap.mediaOverride[path] ?? snap.mediaBody
            return KwayriHTTPResponse(statusCode: 200, body: body)
        }
        guard var body = snap.files[path] else {
            return KwayriHTTPResponse(statusCode: 404, body: Data())
        }
        if snap.corrupt.contains(path) {
            body = Data("{\"v\":2,\"packs\":[".utf8)
        }
        if path == "/data/version.json" {
            let etag = "\"\(sha16(body))\""
            if headers["If-None-Match"] == etag {
                return KwayriHTTPResponse(statusCode: 304, body: Data(), headers: ["ETag": etag])
            }
            return KwayriHTTPResponse(statusCode: 200, body: body, headers: ["ETag": etag])
        }
        return KwayriHTTPResponse(statusCode: 200, body: body)
    }

    // Catalog editing

    var root: [String: Any] {
        jsonObject(state.current.files["/data/version.json"] ?? Data())
    }

    func updateRoot(_ change: (inout [String: Any]) -> Void) {
        var r = root
        change(&r)
        put("/data/version.json", r)
    }

    func put(_ path: String, _ obj: Any) {
        let data = jsonData(obj)
        state.withLock { $0.files[path] = data }
    }

    /// Publishes `obj` at `<prefix><hash><suffix>` and returns the hash.
    @discardableResult
    func putHashed(_ prefix: String, _ obj: Any, suffix: String = ".json") -> String {
        let data = jsonData(obj)
        let h = sha16(data)
        state.withLock { $0.files["\(prefix)\(h)\(suffix)"] = data }
        return h
    }

    /// Publishes a withdrawn list and points the root at its content hash.
    func publishWithdrawn(_ obj: [String: Any]) {
        let data = jsonData(obj)
        state.withLock { $0.files["/data/withdrawn.json"] = data }
        updateRoot { $0["withdrawn"] = sha16(data) }
    }

    func file(_ path: String) -> [String: Any] {
        jsonObject(state.current.files[path] ?? Data())
    }

    var base: [String: Any] { file("/data/b.\(root["base"] as! String).json") }

    func lang(_ code: String) -> [String: Any] {
        file("/data/l/\(code).\((root["langs"] as! [String: Any])[code] as! String).json")
    }

    // Request log

    var paths: [String] { state.current.requests.map(\.path) }
    func count(_ path: String) -> Int { paths.filter { $0 == path }.count }
    func count(prefix: String) -> Int { paths.filter { $0.hasPrefix(prefix) }.count }
    func resetLog() { state.withLock { $0.requests.removeAll() } }
}

final class TestClock: @unchecked Sendable {
    let seconds = LockedBox<Double>(1_800_000_000)
    var now: @Sendable () -> Date {
        { [seconds] in Date(timeIntervalSince1970: seconds.current) }
    }
    func advance(_ by: Double) { seconds.withLock { $0 += by } }
}

func waitUntil(_ timeout: Double = 5, _ condition: () -> Bool) async -> Bool {
    let end = Date().addingTimeInterval(timeout)
    while Date() < end {
        if condition() { return true }
        try? await Task.sleep(nanoseconds: 10_000_000)
    }
    return condition()
}

func makeClient(
    _ origin: FakeOrigin,
    storage: KwayriStorage? = MemoryStorage(),
    lang: String? = "en",
    clock: TestClock = TestClock(),
    jitter: Double = 0,
    device: LockedBox<[String]> = LockedBox(["en-US"]),
    cacheDir: URL? = nil,
    cacheEnabled: Bool = true,
    key: String? = nil,
    requestTimeout: TimeInterval = 15,
    rootTimeout: TimeInterval = 8,
    logs: LockedBox<[String]> = LockedBox([])
) -> KwayriClient {
    KwayriClient(
        cacheDir: cacheDir,
        config: KwayriConfig(
            lang: lang,
            origin: origin.originURL,
            key: key,
            cacheEnabled: cacheEnabled,
            storage: storage,
            requestTimeout: requestTimeout
        ),
        transport: origin,
        clock: clock.now,
        logger: { msg in logs.withLock { $0.append(msg) } },
        jitter: jitter,
        deviceLanguages: { device.current },
        rootTimeout: rootTimeout
    )
}

func tempDir() -> URL {
    let dir = FileManager.default.temporaryDirectory
        .appendingPathComponent("kwayri-ios-test-\(UUID().uuidString)", isDirectory: true)
    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    return dir
}

// MARK: - Contract tables

final class ContractTableTests: XCTestCase {

    func testRootAddressIsFrozenForTheFormat() throws {
        // DELIVERY.md §6: format 2 reads data/version.json forever; every SDK and the build check the same table.
        let raw = try Data(contentsOf: Paths.jsFixtures.appendingPathComponent("delivery-roots.json"))
        let roots = try XCTUnwrap(jsonObject(raw)["roots"] as? [String: Any])
        XCTAssertEqual(roots[String(KwayriClient.deliveryFormat)] as? String, KwayriClient.rootPath)
        XCTAssertEqual(roots["2"] as? String, "data/version.json")
    }

    func testMediaCodesMatchJSFixture() throws {
        let raw = try Data(contentsOf: Paths.jsFixtures.appendingPathComponent("media-codes.json"))
        let table = jsonObject(raw)
        let ok = try XCTUnwrap(table["ok"] as? [[String: Any]])
        let bad = try XCTUnwrap(table["bad"] as? [[String: Any]])
        XCTAssertGreaterThanOrEqual(ok.count, 10)
        for row in ok {
            let code = row["code"] as! String, owner = row["owner"] as! String
            XCTAssertEqual(decodeMedia(code, owner: owner), row["path"] as? String, "ok \(owner) \(code)")
        }
        for row in bad {
            let code = row["code"] as! String, owner = row["owner"] as! String
            XCTAssertNil(decodeMedia(code, owner: owner), "bad (\(row["why"] ?? "")) \(owner) \(code)")
        }
        // Never throws on junk.
        XCTAssertNil(KwayriMediaCode.decodeMedia(nil, owner: "a-01-01"))
        XCTAssertNil(decodeMedia("한글코드한글코드", owner: "a-01-01"))
        XCTAssertNil(decodeMedia(String(repeating: "A", count: 65), owner: "a-01-01"))
        XCTAssertNil(decodeMedia("bQShRsvB", owner: String(repeating: "a", count: 101)))
        XCTAssertNil(decodeMedia("bQShRsvB", owner: ""))
    }

    func testLocaleChainMatchesContract() {
        XCTAssertEqual(LocaleChain.buildChain("pt-PT"), ["pt-BR", "pt", "en", "ko"])
        XCTAssertEqual(LocaleChain.buildChain("ar"), ["en", "ko"])
        XCTAssertEqual(LocaleChain.buildChain("ko-KR"), ["ko", "en"])
        XCTAssertEqual(LocaleChain.buildChain("zh-TW"), ["zh-Hant", "zh", "en", "ko"])
        XCTAssertEqual(LocaleChain.buildChain("zh-CN"), ["zh-Hans", "zh", "en", "ko"])
        XCTAssertEqual(LocaleChain.buildChain("in-ID"), ["id", "en", "ko"])
        XCTAssertEqual(LocaleChain.pickLocale("ja-JP"), "ja")
        XCTAssertNil(LocaleChain.pickLocale("ar-AE"))
        // The catalog list (root `langs`) wins: a language added later matches without a new SDK.
        XCTAssertEqual(LocaleChain.pickLocale("ar-AE", list: ["ko", "en", "ar"]), "ar")
        XCTAssertNil(LocaleChain.pickLocale("zh-TW", list: ["ko", "en", "zh-Hans"]))
        XCTAssertEqual(LocaleChain.detectDeviceLocale(["ar-AE", "fr-CA"], list: LocaleChain.supportedLocales), "fr")
        XCTAssertEqual(LocaleChain.detectDeviceLocale(["ar-AE"], list: LocaleChain.supportedLocales), "en")
    }

    func testPickFileMatchesContract() {
        let asset = Asset(
            id: "bongkkori-01-02",
            collection: CollectionRef(id: "bongkkori-01", name: "Fox"),
            title: "Hug",
            keywords: ["hug"],
            usage: nil,
            lang: "en",
            animated: true,
            files: [
                AssetFile(format: "webp", w: 360, h: 360, bytes: 8034, url: "https://stickers.kwayri.ai/media/orig.webp", preset: "original"),
                AssetFile(format: "webp", w: 180, h: 180, bytes: nil, url: "https://stickers.kwayri.ai/media/thumb.webp", preset: "thumb"),
                AssetFile(format: "png", w: 512, h: 512, bytes: 1, url: "https://stickers.kwayri.ai/media/p512.png", preset: "telegram"),
                AssetFile(format: "webp", w: 360, h: 360, bytes: 24920, url: "https://stickers.kwayri.ai/media/motion.webp", preset: "motion")
            ],
            license: License(url: "https://stickers.kwayri.ai/license"),
            credentials: Credentials(firstPublished: "2026-11-01T19:49:11.270Z"),
            links: AssetLinks(page: "p", embed: "e", oembed: "o")
        )
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: 64, scale: 2, animate: true)?.preset, "motion")
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: 64, scale: 2, animate: false)?.preset, "thumb")
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: 64, scale: 3, animate: false)?.preset, "original")
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: 120, scale: 1, animate: false)?.preset, "thumb")
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: nil, scale: 1, animate: false)?.preset, "original")
        XCTAssertEqual(ToAsset.pickFile(asset: asset, size: 300, scale: 3, animate: false)?.preset, "original")
    }

    func testPickerStringsAll12LocalesLoaded() {
        for lang in LocaleChain.supportedLocales {
            let s = PickerStrings(lang: lang)
            XCTAssertFalse(s.searchPlaceholder.isEmpty, "Missing searchPlaceholder for \(lang)")
            XCTAssertNotEqual(s.searchPlaceholder, "searchPlaceholder", "Unresolved key for \(lang)")
            XCTAssertTrue(s.noResults("hello").contains("hello"))
            XCTAssertTrue(s.stickerLabel("Smile").contains("Smile"))
            XCTAssertTrue(s.packLabel("Demo").contains("Demo"))
            XCTAssertNotEqual(s.still, "still", "Unresolved still key for \(lang)")
            XCTAssertTrue(s.animationBy("@alice").contains("@alice"))
            XCTAssertNotEqual(s.animationByAnonymous, "animationByAnonymous", "Unresolved animationByAnonymous key for \(lang)")
            XCTAssertFalse(s.animationByAnonymous.isEmpty)
            let anon = Variant(id: "v_anon", stickerId: "a-01-01", creatorId: "cr_9f8a12", creator: VariantCreator(id: "cr_9f8a12", handle: nil, name: nil))
            let anonLabel = s.variantLabel(anon)
            XCTAssertEqual(anonLabel, s.animationByAnonymous)
            XCTAssertFalse(anonLabel.contains("cr_9f8a12"))
            let official = Variant(id: "k-a-01-01", stickerId: "a-01-01", creatorId: "kwayri", creator: VariantCreator(id: "kwayri", handle: "kwayri", name: "Kwayri"))
            XCTAssertTrue(s.variantLabel(official).contains("Kwayri"))
            XCTAssertFalse(s.variantLabel(official).contains("@kwayri"))
        }
        XCTAssertEqual(PickerStrings(lang: "ko").recent, "최근")
        XCTAssertEqual(PickerStrings(lang: "en").recent, "Recent")
    }

    func testVariantAttributionMatchesJSFixture() async throws {
        let expected = jsonObject(try Data(contentsOf: Paths.iosExpected))
        let site = try XCTUnwrap(expected["site"] as? String)
        let attrs = try XCTUnwrap(expected["variantAttributions"] as? [String: [String: Any]])
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "ja")
        let maybeBase = try await client.get("bongkkori-01-02")
        let baseAsset = try XCTUnwrap(maybeBase)

        func assertAttr(_ actual: Attribution, _ key: String) throws {
            let e = try XCTUnwrap(attrs[key], "Missing \(key) in js-expected.json")
            XCTAssertEqual(actual.text, e["text"] as? String, key)
            XCTAssertEqual(actual.url, e["url"] as? String, key)
            XCTAssertEqual(actual.html, e["html"] as? String, key)
        }

        try assertAttr(withVariant(baseAsset, nil, site: site).attribution, "none")

        let officialKwayri = Variant(id: "k-bongkkori-01-02", stickerId: "bongkkori-01-02", creatorId: "kwayri", creator: VariantCreator(id: "kwayri", handle: "kwayri", name: "Kwayri"))
        try assertAttr(withVariant(baseAsset, officialKwayri, site: site).attribution, "officialKwayri")

        let officialFlag = Variant(id: "v_staff", stickerId: "bongkkori-01-02", creatorId: "staff_1", creator: VariantCreator(id: "staff_1", handle: "staff", name: "Staff", official: true))
        try assertAttr(withVariant(baseAsset, officialFlag, site: site).attribution, "officialFlag")

        let handleVar = Variant(id: "v_alice_wave", stickerId: "bongkkori-01-02", creatorId: "u_alice", creator: VariantCreator(id: "u_alice", handle: "alice", name: "Alice"))
        try assertAttr(withVariant(baseAsset, handleVar, site: site).attribution, "contributorHandle")

        let anonVar = Variant(id: "v_anon", stickerId: "bongkkori-01-02", creatorId: "cr_9f8a12", creator: VariantCreator(id: "cr_9f8a12", handle: nil, name: nil))
        let anonResult = withVariant(baseAsset, anonVar, site: site)
        try assertAttr(anonResult.attribution, "contributorAnonymous")
        XCTAssertFalse(anonResult.attribution.text.contains("cr_9f8a12"))
        XCTAssertFalse(anonResult.attribution.html.contains("cr_9f8a12"))
    }

    func testDiskMediaLRUEvictsOldest() {
        let dir = tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let cache = DiskMediaLRUCache(dir: dir, maxBytes: 100)
        cache.put("https://example.com/1.webp", data: Data(repeating: 1, count: 45))
        cache.put("https://example.com/2.webp", data: Data(repeating: 2, count: 45))
        XCTAssertNotNil(cache.get("https://example.com/1.webp"))
        cache.put("https://example.com/3.webp", data: Data(repeating: 3, count: 45))
        XCTAssertLessThanOrEqual(cache.currentBytes(), 100)
        XCTAssertTrue(cache.contains("https://example.com/1.webp"))
        XCTAssertFalse(cache.contains("https://example.com/2.webp"))
        XCTAssertTrue(cache.contains("https://example.com/3.webp"))
    }

    /// `search-cases.json`: every case, same ids in the same order (CACHE.md §6).
    func testSearchCasesFixtureSameOrder() async throws {
        let raw = try Data(contentsOf: Paths.jsFixtures.appendingPathComponent("search-cases.json"))
        let cases = try XCTUnwrap(try JSONSerialization.jsonObject(with: raw) as? [[String: Any]])
        XCTAssertGreaterThanOrEqual(cases.count, 20)
        let origin = FakeOrigin()
        for (i, c) in cases.enumerated() {
            let lang = c["lang"] as! String
            let q = c["q"] as! String
            let client = makeClient(origin, lang: lang)
            let options = SearchOptions(
                emotion: c["emotion"] as? String,
                limit: ToAsset.intValue(c["limit"]) ?? 48,
                offset: ToAsset.intValue(c["offset"]) ?? 0
            )
            let actual = try await client.search(q, options: options).map(\.id)
            XCTAssertEqual(actual, ToAsset.stringArray(c["ids"]), "case #\(i) lang=\(lang) q=\(q)")
        }
    }

    /// Emotion chips (language file `chips`, CACHE.md §7) and the chip filter (`q` → `label`, §6.6) against the JS reference.
    func testEmotionChipsAndFilterMatchJS() async throws {
        let expected = jsonObject(try Data(contentsOf: Paths.iosExpected))
        let emotions = try XCTUnwrap(expected["emotions"] as? [String: Any])
        let origin = FakeOrigin()
        for code in ["en", "ko", "ja"] {
            let rows = try XCTUnwrap(emotions[code] as? [[String: Any]])
            let client = makeClient(origin, lang: code)
            let chips = try await client.emotions()
            XCTAssertEqual(chips.map(\.id), rows.map { $0["id"] as! String }, code)
            XCTAssertEqual(chips.map(\.label), rows.map { $0["label"] as! String }, code)
            for row in rows {
                let id = row["id"] as! String
                let got = try await client.search("", options: SearchOptions(emotion: id)).map(\.id)
                XCTAssertEqual(got, ToAsset.stringArray(row["ids"]), "\(code) chip \(id)")
            }
        }
        // With a query too: the query's order, kept to the chip's set.
        let client = makeClient(origin, lang: "en")
        let love = try await client.search("love").map(\.id)
        let happyRow = (emotions["en"] as! [[String: Any]]).first { $0["id"] as? String == "좋아" }!
        let happy = Set(ToAsset.stringArray(happyRow["ids"]))
        let both = try await client.search("love", options: SearchOptions(emotion: "좋아")).map(\.id)
        XCTAssertEqual(both, love.filter { happy.contains($0) })
        XCTAssertFalse(both.isEmpty)
        let unknown = try await client.search("", options: SearchOptions(emotion: "nope"))
        XCTAssertEqual(unknown, [])

        // `q` wins over `label` when the chip has one.
        let file = ToAsset.LangFile(
            lang: "en",
            chips: [SearchEngine.ChipEntry(id: "고마워", label: "thanks", q: "thank you")],
            stickers: ["p-01-01": ["Thank you!", "thank you"], "p-01-02": ["Thanks", "thanks"]]
        )
        let ids = SearchEngine.search(ids: ["p-01-01", "p-01-02"], query: "", emotionId: "고마워", lang: file, withdrawn: .init())
        XCTAssertEqual(ids, ["p-01-01"])
    }

    /// toAsset A (pack detail) and B (base row) against the JS reference (ASSET.md §2).
    func testToAssetABMatchesJS() async throws {
        let expected = jsonObject(try Data(contentsOf: Paths.iosExpected))
        let assets = try XCTUnwrap(expected["assets"] as? [String: [String: Any]])
        XCTAssertEqual(assets.count, 10)
        let origin = FakeOrigin()
        for (label, e) in assets.sorted(by: { $0.key < $1.key }) {
            let parts = label.split(separator: "|").map(String.init)
            let (kind, id, code) = (parts[0], parts[1], parts[2])
            let client = makeClient(origin, lang: code)
            let actual: Asset
            if kind == "A" {
                let fetched1 = try await client.get(id)
                actual = try XCTUnwrap(fetched1, label)
            } else if kind == "D" {
                // draw(): no language file at all.
                let before = origin.count(prefix: "/data/l/")
                let drawn = try await client.draw(id)
                actual = try XCTUnwrap(drawn, label)
                XCTAssertEqual(origin.count(prefix: "/data/l/"), before, "draw must not fetch a language file")
            } else {
                // B comes from a search result.
                let query = id == "bongkkori-01-02" ? "Hug" : "사랑"
                let fetched2 = try await client.search(query).first { $0.id == id }
                actual = try XCTUnwrap(fetched2, label)
            }
            assertAsset(actual, e, label)
        }
    }

    /// 움직임은 opt-in(ASSET.md §1) — JS `core.test.mjs`의 'motion is opt-in'과 같은 내용.
    /// 콜드 캐시 팩 열기(motion include): a:1 스티커의 매니페스트를 하나씩 기다리지 않고 동시 6개까지 나눠 읽는다(JS Promise.all과 같은 결과).
    func testCollectionIncludeReadsManifestsInParallel() async throws {
        let origin = FakeOrigin()
        try slowManifestsForEveryMarkedSticker(origin)
        let client = makeClient(origin, lang: "en", cacheEnabled: false)
        let fetched = try await client.collection("bongkkori-01", motion: KwayriMotion.include)
        let pack = try XCTUnwrap(fetched)
        let peak = origin.state.current.slowPeak
        XCTAssertGreaterThan(peak, 1, "병렬로 읽는다")
        XCTAssertLessThanOrEqual(peak, KwayriClient.motionParallel, "동시 상한")
        XCTAssertEqual(pack.stickers.first { $0.id == "bongkkori-01-02" }?.animated, true)
        XCTAssertTrue(pack.stickers.filter { $0.id != "bongkkori-01-02" }.allSatisfy { !$0.animated })
    }

    /// 팩 열기를 취소하면 바로 끝나고(CancellationError), 취소한 뒤로는 변형 파일 요청이 하나도 새로 나가지 않는다.
    /// 변형 색인을 기다리는 중의 취소와 첫 매니페스트 차례 중의 취소를 모두 본다.
    func testCancelledCollectionStopsAtOnceAndLaunchesNoMoreManifests() async throws {
        let variantRequests = { (origin: FakeOrigin) in origin.state.current.requests.filter { $0.path.hasPrefix("/data/variants/") }.count }
        let manifestRequests = { (origin: FakeOrigin) in
            origin.state.current.requests.filter { $0.path.hasPrefix("/data/variants/") && !$0.path.contains("/index.") }.count
        }
        for duringIndex in [true, false] {
            let origin = FakeOrigin()
            try slowManifestsForEveryMarkedSticker(origin)
            let client = makeClient(origin, lang: "en", cacheEnabled: false)
            let task = Task { try await client.collection("bongkkori-01", motion: KwayriMotion.include) }
            // 색인 요청이 떠 있을 때(duringIndex) 또는 매니페스트 요청이 떠 있을 때 취소한다
            for _ in 0..<400 where (duringIndex ? origin.state.current.slowLive == 0 : manifestRequests(origin) == 0) {
                try await Task.sleep(nanoseconds: 2_000_000)
            }
            XCTAssertGreaterThan(origin.state.current.slowLive, 0, "요청이 떠 있는 중에 취소한다(duringIndex=\(duringIndex))")
            if duringIndex { XCTAssertEqual(manifestRequests(origin), 0, "색인을 기다리는 중") }
            let started = Date()
            task.cancel()
            let atCancel = variantRequests(origin)
            let result = await task.result
            XCTAssertLessThan(Date().timeIntervalSince(started), 0.1, "느린 요청을 기다리지 않고 바로 끝난다(duringIndex=\(duringIndex))")
            XCTAssertThrowsError(try result.get()) { XCTAssertTrue($0 is CancellationError, "\($0)") }
            try await Task.sleep(nanoseconds: 600_000_000) // 이미 떠 있던 요청이 끝날 시간
            XCTAssertEqual(variantRequests(origin), atCancel, "취소한 뒤 새 변형 요청 0(duringIndex=\(duringIndex))")
        }
    }

    /// 콜드 캐시에서 취소하면 받지 못한 데이터는 오프라인 오류가 아니라 CancellationError로 끝난다.
    /// (색인·뿌리는 취소와 무관한 배경 확인이 받아 오므로 답이 나올 수도 있다 — 실패라면 늘 CancellationError여야 한다.
    /// 팩 상세는 취소된 호출만 요청하므로 collection은 반드시 CancellationError.)
    func testCancelledColdCallsThrowCancellationNotOffline() async throws {
        for call in ["get", "collection", "collection-still", "collections"] {
            let origin = FakeOrigin()
            let client = makeClient(origin, lang: "en", cacheEnabled: false)
            let task = Task { () async throws -> Void in
                switch call {
                case "get": _ = try await client.get("bongkkori-01-02")
                case "collection": _ = try await client.collection("bongkkori-01", motion: KwayriMotion.include)
                case "collection-still": _ = try await client.collection("bongkkori-01")
                default: _ = try await client.collections()
                }
            }
            task.cancel()
            let result = await task.result
            if call == "collection" || call == "collection-still" {
                XCTAssertThrowsError(try result.get(), call) { XCTAssertTrue($0 is CancellationError, "\(call): \($0)") }
            } else if case .failure(let error) = result {
                XCTAssertTrue(error is CancellationError, "\(call): \(error)")
            }
        }
    }

    /// a:1 스티커마다 매니페스트를 두고(01-02만 실제 공식 움직임) 매니페스트 응답을 0.15초 늦춘다. a:1 id 목록을 돌려준다.
    @discardableResult
    private func slowManifestsForEveryMarkedSticker(_ origin: FakeOrigin) throws -> [String] {
        let packData = try XCTUnwrap(origin.state.current.files.first { $0.key.hasPrefix("/data/p/bongkkori-01.") }?.value)
        let marked = ((jsonObject(packData)["stickers"] as? [[String: Any]]) ?? []).compactMap { ToAsset.intValue($0["a"]) == 1 ? $0["id"] as? String : nil }
        XCTAssertGreaterThan(marked.count, KwayriClient.motionParallel, "a:1 스티커가 상한보다 많아야 상한을 본다")
        let real = try XCTUnwrap(origin.state.current.files["/data/variants/bongkkori-01-02/46dee7f7171d40b6.json"])
        var entries: [String: Any] = [:]
        for sid in marked {
            let body = sid == "bongkkori-01-02" ? real : jsonData(["v": 1, "stickerId": sid, "revision": 1, "variants": [Any]()])
            let h = sha16(body)
            origin.state.withLock { $0.files["/data/variants/\(sid)/\(h).json"] = body }
            entries[sid] = ["revision": 1, "manifest": h, "count": 1]
        }
        let index = jsonData(["v": 1, "stickers": entries])
        let indexHash = sha16(index)
        origin.state.withLock { s in
            s.files["/data/variants/index.\(indexHash).json"] = index
            s.slowPrefix = "/data/variants/"
        }
        origin.updateRoot { $0["variants"] = indexHash }
        return marked
    }

    func testMotionIsOptIn() async throws {
        // 공용 대조표의 팩 상세에는 움직이는 파일이 없고 a:1 표시만 있다.
        let packDir = Paths.fixtureData.appendingPathComponent("p", isDirectory: true)
        for name in try FileManager.default.contentsOfDirectory(atPath: packDir.path) {
            let detail = jsonObject(try Data(contentsOf: packDir.appendingPathComponent(name)))
            for s in (detail["stickers"] as? [[String: Any]]) ?? [] {
                let presets = ((s["files"] as? [[String: Any]]) ?? []).compactMap { $0["preset"] as? String }
                XCTAssertTrue(presets.allSatisfy { !ToAsset.motionPresets.contains($0) }, "\(name) \(s["id"] ?? "")")
            }
        }
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "en")
        let fetchedStill = try await client.get("bongkkori-01-02")
        let still = try XCTUnwrap(fetchedStill)
        XCTAssertFalse(still.animated)
        XCTAssertTrue(still.motionAvailable)
        XCTAssertTrue(still.files.allSatisfy { $0.preset != "motion" })
        XCTAssertEqual(origin.count(prefix: "/data/variants/"), 0, "기본 get은 변형(움직임) 파일을 받지 않는다")
        let plainOther = try await client.get("aengkol-01-01")
        XCTAssertEqual(plainOther?.motionAvailable, false)
        let pack = try await client.collection("bongkkori-01")
        XCTAssertTrue(try XCTUnwrap(pack).stickers.allSatisfy { !$0.animated })
        XCTAssertEqual(origin.count(prefix: "/data/variants/"), 0)

        let fetchedMoving = try await client.get("bongkkori-01-02", motion: KwayriMotion.include)
        let moving = try XCTUnwrap(fetchedMoving)
        XCTAssertTrue(moving.animated)
        XCTAssertTrue(moving.motionAvailable)
        let fetchedOfficial = await client.variant("bongkkori-01-02", variantId: "k-bongkkori-01-02")
        let official = try XCTUnwrap(fetchedOfficial)
        XCTAssertEqual(moving.files.first { $0.preset == "motion" }?.url, official.files.motion?.url)
        XCTAssertEqual(ToAsset.pickFile(asset: moving, size: 64)?.url, official.files.motion?.url)
        XCTAssertEqual(ToAsset.pickFile(asset: still, size: 64, scale: 2)?.preset, "thumb", "정지 Asset은 animate를 켜 둬도 정지 그림")
        // "include"가 아닌 값은 기본값(정지 그림)이다.
        let other = try await client.get("bongkkori-01-02", motion: "best")
        XCTAssertEqual(other?.animated, false)
        let fetchedPackMoving = try await client.collection("bongkkori-01", motion: KwayriMotion.include)
        let packMoving = try XCTUnwrap(fetchedPackMoving)
        XCTAssertEqual(packMoving.stickers.first { $0.id == "bongkkori-01-02" }?.animated, true)
        XCTAssertEqual(packMoving.stickers.first { $0.id == "bongkkori-01-01" }?.animated, false)

        let found = try await client.search("사랑")
        XCTAssertTrue(found.allSatisfy { a in !a.animated && a.files.allSatisfy { $0.preset == "thumb" } })
        let b = try await client.search("Hug").first { $0.id == "bongkkori-01-02" }
        XCTAssertEqual(b?.animated, false)
        XCTAssertEqual(b?.motionAvailable, true)

        // 움직이는 파일이 남은 옛 팩 상세: 기본은 빼고, include면 그대로 둔다(옛 데이터 호환).
        let thumb = ((origin.base["stickers"] as? [[String: Any]]) ?? []).first { $0["id"] as? String == "bongkkori-01-02" }?["t"] as? String
        let legacy: [String: Any] = ["id": "bongkkori-01-02", "files": [
            ["f": try XCTUnwrap(thumb), "w": 180, "h": 180, "preset": "thumb"],
            ["url": "https://stickers.test/media/x.webp", "w": 360, "h": 360, "preset": "motion"]
        ]]
        let plain = ToAsset.fromPackSticker(sticker: legacy, detail: nil, packRow: nil, lang: nil, origin: origin.originURL, site: "https://stickers.kwayri.ai")
        XCTAssertEqual(plain.files.map(\.preset), ["thumb"])
        XCTAssertTrue(plain.motionAvailable)
        XCTAssertFalse(plain.animated)
        let asked = ToAsset.fromPackSticker(sticker: legacy, detail: nil, packRow: nil, lang: nil, origin: origin.originURL, site: "https://stickers.kwayri.ai", motion: KwayriMotion.include)
        XCTAssertEqual(asked.files.map(\.preset), ["thumb", "motion"])
        XCTAssertTrue(asked.animated)

        // 저장해 둔 옛 Asset(JSON, motionAvailable 없음)도 읽힌다.
        var oldJSON = try JSONSerialization.jsonObject(with: JSONEncoder().encode(still)) as! [String: Any]
        oldJSON.removeValue(forKey: "motionAvailable")
        let decoded = try JSONDecoder().decode(Asset.self, from: JSONSerialization.data(withJSONObject: oldJSON))
        XCTAssertFalse(decoded.motionAvailable)
        XCTAssertEqual(decoded.id, still.id)
        XCTAssertEqual(try JSONDecoder().decode(Asset.self, from: JSONEncoder().encode(still)), still)
    }

    private func assertAsset(_ a: Asset, _ e: [String: Any], _ label: String) {
        XCTAssertEqual(a.id, e["id"] as? String, label)
        XCTAssertEqual(a.kind, e["kind"] as? String, label)
        let col = e["collection"] as! [String: Any]
        XCTAssertEqual(a.collection.id, col["id"] as? String, label)
        XCTAssertEqual(a.collection.name, col["name"] as? String, label)
        XCTAssertEqual(a.title, e["title"] as? String, label)
        XCTAssertEqual(a.keywords, ToAsset.stringArray(e["keywords"]), label)
        XCTAssertEqual(a.usage, e["usage"] as? String, label)
        XCTAssertEqual(a.lang, e["lang"] as? String, label)
        XCTAssertEqual(a.animated, e["animated"] as? Bool, label)
        XCTAssertEqual(a.motionAvailable, e["motionAvailable"] as? Bool, label)
        let files = e["files"] as! [[String: Any]]
        XCTAssertEqual(a.files.count, files.count, label)
        for (f, ef) in zip(a.files, files) {
            XCTAssertEqual(f.format, ef["format"] as? String, label)
            XCTAssertEqual(f.w, ToAsset.intValue(ef["w"]), label)
            XCTAssertEqual(f.h, ToAsset.intValue(ef["h"]), label)
            XCTAssertEqual(f.bytes, ToAsset.int64Value(ef["bytes"]), label)
            XCTAssertEqual(f.url, ef["url"] as? String, label)
            XCTAssertEqual(f.preset, ef["preset"] as? String, label)
        }
        let attribution = e["attribution"] as! [String: Any]
        XCTAssertEqual(a.attribution.text, attribution["text"] as? String)
        XCTAssertEqual(a.attribution.html, attribution["html"] as? String)
        let license = e["license"] as! [String: Any]
        XCTAssertEqual(a.license.code, license["code"] as? String)
        XCTAssertEqual(a.license.url, license["url"] as? String, label)
        let credentials = e["credentials"] as! [String: Any]
        XCTAssertEqual(a.credentials.firstPublished, credentials["firstPublished"] as? String, label)
        let links = e["links"] as! [String: Any]
        XCTAssertEqual(a.links.page, links["page"] as? String)
        XCTAssertEqual(a.links.embed, links["embed"] as? String)
        XCTAssertEqual(a.links.oembed, links["oembed"] as? String)
        XCTAssertNil(a.variant)
    }
}

// MARK: - Delivery: what is fetched and when (CACHE.md §3)

final class DeliveryTests: XCTestCase {

    func testCreatingAClientUsesNoNetworkThenOnlyNeededFiles() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "en")
        _ = client.lang
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(origin.paths, [], "creating a client must not touch the network")

        let root = origin.root
        let fetched3 = try await client.draw("aengkol-01-01")
        let asset = try XCTUnwrap(fetched3)
        let packHash = (origin.base["packs"] as! [[String: Any]]).first { $0["slug"] as? String == "aengkol-01" }!["detail"] as! String
        XCTAssertEqual(Set(origin.paths), [
            "/data/version.json",
            "/data/b.\(root["base"] as! String).json",
            "/data/withdrawn.json",
            "/data/p/aengkol-01.\(packHash).json"
        ])
        XCTAssertEqual(origin.count("/data/version.json"), 1)
        XCTAssertNil(origin.state.current.requests.first?.headers["If-None-Match"])
        XCTAssertEqual(origin.state.current.requests.first { $0.path == "/data/withdrawn.json" }?.query, "v=\(root["withdrawn"] as! String)")
        XCTAssertTrue(asset.files.allSatisfy { $0.url.hasPrefix("https://stickers.test/media/") })
        XCTAssertEqual(asset.files.first?.url, "https://stickers.test/media/aengkol-01/kwayri-aengkol-01-01.75bd58b0.webp")

        // Search adds exactly one language file; the same pack again adds nothing.
        _ = try await client.search("love")
        _ = try await client.get("aengkol-01-02")
        let enHash = (root["langs"] as! [String: Any])["en"] as! String
        XCTAssertEqual(origin.count("/data/l/en.\(enHash).json"), 1)
        XCTAssertEqual(origin.count(prefix: "/data/l/"), 1)
        XCTAssertEqual(origin.paths.count, 5)
        for old in ["/data/index.json", "/data/packs.json", "/data/chips.json"] { XCTAssertEqual(origin.count(old), 0) }
        XCTAssertEqual(origin.count(prefix: "/data/i18n/"), 0)
        XCTAssertEqual(origin.count(prefix: "/data/packs/"), 0)
    }

    func testDailyCheckWithJitterAndETag304() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let clock = TestClock()
        let first = makeClient(origin, storage: storage, clock: clock, jitter: 0.1)
        _ = try await first.draw("aengkol-01-01")
        first.close()
        origin.resetLog()

        // A new run 1 hour later: served from the store, no request at all.
        clock.advance(3600)
        let client = makeClient(origin, storage: storage, clock: clock, jitter: 0.1)
        _ = try await client.draw("aengkol-01-01")
        _ = try await client.draw("jureunat-01-01")
        XCTAssertEqual(origin.count("/data/version.json"), 0)

        // 25h: still inside 24h × 1.1.
        clock.advance(24 * 3600)
        _ = try await client.draw("aengkol-01-01")
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 0)

        // 27h: due — a background check with If-None-Match → 304, nothing else downloaded.
        clock.advance(2 * 3600)
        origin.resetLog()
        _ = try await client.draw("aengkol-01-01")
        let checked = await waitUntil { origin.count("/data/version.json") == 1 && !client.isCheckInFlight }
        XCTAssertTrue(checked)
        let req = try XCTUnwrap(origin.state.current.requests.first { $0.path == "/data/version.json" })
        XCTAssertNotNil(req.headers["If-None-Match"])
        XCTAssertEqual(origin.paths, ["/data/version.json"])

        // Coming to the foreground right after: not due again.
        client.onAppForeground()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 1)
        _ = try await client.draw("aengkol-01-01")
        XCTAssertEqual(origin.count("/data/version.json"), 1)
    }

    func testForegroundChecksOnlyAfterDataWasUsedAndWhenDue() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        client.onAppForeground()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(origin.paths, [], "foreground before any data use must not fetch")
        _ = try await client.draw("aengkol-01-01")
        origin.resetLog()
        clock.advance(25 * 3600)
        client.onAppForeground()
        let checked = await waitUntil { origin.count("/data/version.json") == 1 }
        XCTAssertTrue(checked)
    }

    func testNoBackgroundTimerOnlyUseForegroundOrRefreshCheck() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        _ = try await client.draw("aengkol-01-01")
        origin.resetLog()
        clock.advance(3 * 24 * 3600)
        try await Task.sleep(nanoseconds: 300_000_000)
        XCTAssertEqual(origin.paths, [], "time passing alone never checks")
        _ = try await client.draw("aengkol-01-01")
        let checked = await waitUntil { origin.count("/data/version.json") == 1 }
        XCTAssertTrue(checked)
    }

    func testUnknownPackRechecksTheRootAtMostEveryTenMinutes() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        _ = try await client.draw("aengkol-01-01")
        let missing = try await client.draw("newpack-01-01")
        XCTAssertNil(missing)
        XCTAssertEqual(origin.count("/data/version.json"), 1, "just checked: no second root request")

        // A newer catalog gains a pack; a friend sends a sticker from it.
        var base = origin.base
        var detail = origin.file("/data/p/aengkol-01.\((base["packs"] as! [[String: Any]]).first { $0["slug"] as? String == "aengkol-01" }!["detail"] as! String).json")
        detail["slug"] = "newpack-01"
        var stickers = detail["stickers"] as! [[String: Any]]
        stickers = [stickers[0]]
        stickers[0]["id"] = "newpack-01-01"
        stickers[0]["files"] = []
        detail["stickers"] = stickers
        let dh = origin.putHashed("/data/p/newpack-01.", detail)
        var packs = base["packs"] as! [[String: Any]]
        packs.append(["slug": "newpack-01", "cover": "x", "count": 1, "animated": false, "publishedAt": "2026-12-06T00:00:00Z", "detail": dh])
        base["packs"] = packs
        var rows = base["stickers"] as! [[String: Any]]
        rows.append(["id": "newpack-01-01", "t": "x"])
        base["stickers"] = rows
        let bh = origin.putHashed("/data/b.", base)
        origin.updateRoot { $0["base"] = bh }

        clock.advance(11 * 60)
        let drawn = try await client.draw("newpack-01-01")
        XCTAssertEqual(drawn?.id, "newpack-01-01")
        XCTAssertEqual(origin.count("/data/version.json"), 2)

        // Still unknown ids do not hammer the root: once per 10 minutes.
        _ = try await client.draw("ghost-01-01")
        _ = try await client.draw("ghost-01-02")
        XCTAssertEqual(origin.count("/data/version.json"), 2)
        clock.advance(11 * 60)
        _ = try await client.draw("ghost-01-03")
        _ = try await client.draw("ghost-01-04")
        XCTAssertEqual(origin.count("/data/version.json"), 3)
    }

    func testFailureRetriesAfterOneHourAnd429HonoursRetryAfter() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        _ = try await client.draw("aengkol-01-01")

        // 500 on the root: the next try waits an hour.
        origin.state.withLock { $0.status["/data/version.json"] = 500 }
        clock.advance(25 * 3600)
        origin.resetLog()
        _ = try await client.draw("aengkol-01-01")
        var settled = await waitUntil { origin.count("/data/version.json") == 1 && !client.isCheckInFlight }
        XCTAssertTrue(settled)
        clock.advance(30 * 60)
        _ = try await client.draw("aengkol-01-01")
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 1, "no retry within an hour")
        clock.advance(31 * 60)
        _ = try await client.draw("aengkol-01-01")
        settled = await waitUntil { origin.count("/data/version.json") == 2 && !client.isCheckInFlight }
        XCTAssertTrue(settled)

        // 429 with Retry-After: 2 hours; refresh() also waits.
        origin.state.withLock {
            $0.status["/data/version.json"] = 429
            $0.responseHeaders["/data/version.json"] = ["Retry-After": "7200"]
        }
        clock.advance(3601)
        _ = try await client.draw("aengkol-01-01")
        settled = await waitUntil { origin.count("/data/version.json") == 3 && !client.isCheckInFlight }
        XCTAssertTrue(settled)
        clock.advance(3600)
        let refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        _ = try await client.draw("aengkol-01-01")
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 3)
        origin.state.withLock { $0.status.removeAll() }
        clock.advance(3601)
        _ = try await client.draw("aengkol-01-01")
        settled = await waitUntil { origin.count("/data/version.json") == 4 && !client.isCheckInFlight }
        XCTAssertTrue(settled)
        // Data kept working throughout.
        let title = try await client.get("aengkol-01-01")?.title
        XCTAssertEqual(title, "Woohoo!")
    }

    func testClockGoingBackCountsAsStale() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let clock = TestClock()
        _ = try await makeClient(origin, storage: storage, clock: clock).draw("aengkol-01-01")
        origin.resetLog()
        clock.advance(-10 * 24 * 3600)
        let client = makeClient(origin, storage: storage, clock: clock)
        _ = try await client.draw("aengkol-01-01")
        let checked = await waitUntil { origin.count("/data/version.json") == 1 && !client.isCheckInFlight }
        XCTAssertTrue(checked)
        // The check time is now again: the next use is not due.
        _ = try await client.draw("aengkol-01-01")
        try await Task.sleep(nanoseconds: 50_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 1)
    }

    func testFirstInstallOfflineThrowsNetworkThenWaitsTenSeconds() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        origin.state.withLock { $0.offline = true }
        let client = makeClient(origin, clock: clock)
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("expected network")
        } catch KwayriError.network {}
        do {
            _ = try await client.search("love")
            XCTFail("expected network")
        } catch KwayriError.network {}
        let variants = await client.variants("bongkkori-01-02")
        XCTAssertEqual(variants, [])
        let resolved = await client.resolveVariant("bongkkori-01-02")
        XCTAssertNil(resolved)
        XCTAssertEqual(origin.count("/data/version.json"), 1, "every automatic entry waits for the next attempt time")
        client.onAppForeground()
        try await Task.sleep(nanoseconds: 100_000_000)
        XCTAssertEqual(origin.count("/data/version.json"), 1)

        // Back online: a first install tries again after 10 seconds (not an hour).
        origin.state.withLock { $0.offline = false }
        clock.advance(5)
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("expected network")
        } catch KwayriError.network {}
        clock.advance(6)
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.title, "Woohoo!")

        // refresh() is the one entry that does not wait.
        let refreshOrigin = FakeOrigin()
        refreshOrigin.state.withLock { $0.status["/data/version.json"] = 503 }
        let other = makeClient(refreshOrigin, clock: clock)
        _ = try? await other.get("aengkol-01-01")
        refreshOrigin.state.withLock { $0.status.removeAll() }
        let ok = await other.refresh()
        XCTAssertTrue(ok)
    }

    func testOfflineRestartServesEverythingFromTheStore() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let clock = TestClock()
        let online = makeClient(origin, storage: storage, clock: clock)
        _ = try await online.get("bongkkori-01-02")
        _ = try await online.search("love")
        _ = try await online.collections()
        _ = await online.variants("bongkkori-01-02")
        online.close()

        // Airplane mode, a month later (due): everything still answers, the failed check is silent.
        origin.state.withLock { $0.offline = true }
        clock.advance(30 * 24 * 3600)
        let offline = makeClient(origin, storage: storage, clock: clock)
        let asset = try await offline.get("bongkkori-01-02")
        XCTAssertEqual(asset?.title, "Hug me!")
        let found = try await offline.search("love").map(\.id)
        XCTAssertEqual(found.first, "jureunat-01-01")
        let cols = try await offline.collections()
        XCTAssertEqual(cols.count, 3)
        let variants = await offline.variants("bongkkori-01-02")
        XCTAssertEqual(variants.count, 3)
        // A pack never opened: the base thumbnail stands in (no crash, no error).
        let never = try await offline.get("jureunat-01-03")
        XCTAssertEqual(never?.files.map(\.preset), ["thumb"])
    }

    func testKeyModeReadsTheSameStaticDelivery() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, key: "kw_pk_live_test")
        XCTAssertTrue(client.isKeyMode)
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.title, "Woohoo!")
        let found = try await client.search("love")
        XCTAssertFalse(found.isEmpty)
        XCTAssertTrue(origin.paths.allSatisfy { $0.hasPrefix("/data/") })
        XCTAssertTrue(origin.state.current.requests.allSatisfy { $0.headers["X-Kwayri-Key"] == nil })
    }

    /// Root `files` (https only): data files and pictures come from there; the root stays on the client origin.
    func testRootFilesOriginServesDataAndPictures() async throws {
        let origin = FakeOrigin()
        origin.updateRoot { $0["files"] = "https://cdn.test/" }
        let filesHost = LockedBox<[String]>([])
        let cdn = FakeOrigin(origin: "https://cdn.test")
        let router = RoutingTransport(main: origin, cdn: cdn, cdnHosts: filesHost)
        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage()),
            transport: router,
            jitter: 0,
            deviceLanguages: { ["en"] }
        )
        let fetched4 = try await client.get("aengkol-01-01")
        let asset = try XCTUnwrap(fetched4)
        XCTAssertEqual(origin.paths, ["/data/version.json"])
        XCTAssertTrue(cdn.paths.contains { $0.hasPrefix("/data/b.") })
        XCTAssertTrue(cdn.paths.contains { $0.hasPrefix("/data/p/aengkol-01.") })
        XCTAssertTrue(asset.files.allSatisfy { $0.url.hasPrefix("https://cdn.test/media/") })

        // Not https → ignored.
        let plain = FakeOrigin()
        plain.updateRoot { $0["files"] = "http://cdn.test" }
        let other = makeClient(plain)
        let a2 = try await other.get("aengkol-01-01")
        XCTAssertTrue(a2?.files.first?.url.hasPrefix("https://stickers.test/media/") == true)
    }
}

/// Sends requests to the origin whose host matches the URL.
final class RoutingTransport: KwayriHTTPTransport, @unchecked Sendable {
    let main: FakeOrigin
    let cdn: FakeOrigin
    init(main: FakeOrigin, cdn: FakeOrigin, cdnHosts: LockedBox<[String]>) {
        self.main = main
        self.cdn = cdn
        let files = main.state.current.files.filter { $0.key != "/data/version.json" }
        cdn.state.withLock { $0.files = files }
    }
    func get(url: URL, headers: [String: String]) async throws -> KwayriHTTPResponse {
        url.host == "cdn.test" ? try await cdn.get(url: url, headers: headers) : try await main.get(url: url, headers: headers)
    }
}

// MARK: - Swap and failures (CACHE.md §3.4–3.6, DELIVERY.md §3.3)

final class FailureTests: XCTestCase {

    /// Publishes a new base whose first pack has a new name in `en` and returns the new base hash.
    private func publishNewCatalog(_ origin: FakeOrigin, corruptBase: Bool) -> (base: String, en: String) {
        var base = origin.base
        var rows = base["stickers"] as! [[String: Any]]
        rows.removeLast()
        base["stickers"] = rows
        let baseHash = origin.putHashed("/data/b.", base)
        var en = origin.lang("en")
        var packs = en["packs"] as! [String: Any]
        packs["aengkol-01"] = "Peacock v2"
        en["packs"] = packs
        let enHash = origin.putHashed("/data/l/en.", en)
        if corruptBase {
            // Bytes that do not match the hash in the name (valid JSON, different bytes).
            origin.state.withLock { $0.files["/data/b.\(baseHash).json"] = jsonData(["v": 2, "packs": [], "stickers": []]) }
        }
        origin.updateRoot { r in
            r["base"] = baseHash
            var langs = r["langs"] as! [String: Any]
            langs["en"] = enHash
            r["langs"] = langs
        }
        return (baseHash, enHash)
    }

    func testSwapIsAllOrNothingOnHashMismatch() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage)
        let oldNames = try await client.collections().map(\.name)
        XCTAssertTrue(oldNames.contains("Drama Queen Peacock"))
        let oldRootStored = storage.get("https://stickers.test|kw2:root")
        let originalBase = "/data/b.\(origin.root["base"] as! String).json"

        let published = publishNewCatalog(origin, corruptBase: true)
        let refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        XCTAssertEqual(storage.get("https://stickers.test|kw2:root"), oldRootStored, "root must not be stored when a child fails")
        // The new language file was fetched fine but not swapped in either.
        let names = try await client.collections().map(\.name)
        XCTAssertTrue(names.contains("Drama Queen Peacock"))
        let count = try await client.search("peacock").count
        XCTAssertEqual(count, 24)

        // Fixed on the server: the next try swaps everything in.
        var fixed = origin.file(originalBase)
        var rows = fixed["stickers"] as! [[String: Any]]
        rows.removeLast()
        fixed["stickers"] = rows
        let goodHash = origin.putHashed("/data/b.", fixed)
        XCTAssertEqual(goodHash, published.base)
        let second = await client.refresh()
        XCTAssertTrue(second)
        let newNames = try await client.collections().map(\.name)
        XCTAssertTrue(newNames.contains("Peacock v2"))
        XCTAssertNotEqual(storage.get("https://stickers.test|kw2:root"), oldRootStored)
        let removed = try await client.search("hug").map(\.id)
        XCTAssertFalse(removed.contains("bongkkori-01-24"))
    }

    func testDrawOnlyDeviceNeverFetchesALanguageFile() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "ja")
        let drawn = try await client.draw("aengkol-01-01")
        XCTAssertEqual(drawn?.title, "やったー！")
        _ = publishNewCatalog(origin, corruptBase: false)
        let changed = await client.refresh()
        XCTAssertTrue(changed)
        XCTAssertEqual(origin.count(prefix: "/data/l/"), 0, "a device that only draws never downloads a language file")
    }

    func testHeldLanguageFailureHoldsTheWholeSwapButPacksMayFailAlone() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage, lang: "en")
        _ = try await client.search("love")
        _ = try await client.get("aengkol-01-01")
        let oldRoot = storage.get("https://stickers.test|kw2:root")

        // The held language (en) fails while an old copy is held: the root is not replaced.
        let published = publishNewCatalog(origin, corruptBase: false)
        origin.state.withLock { $0.status["/data/l/en.\(published.en).json"] = 500 }
        var changed = await client.refresh()
        XCTAssertFalse(changed)
        XCTAssertEqual(storage.get("https://stickers.test|kw2:root"), oldRoot)
        XCTAssertEqual(origin.count(prefix: "/data/l/ko."), 0, "no silent switch to another language")
        origin.state.withLock { $0.status.removeAll() }

        // A held pack detail that fails does not hold the root: it keeps its last good copy until it can be fetched.
        var detail = origin.file("/data/p/aengkol-01.\((origin.base["packs"] as! [[String: Any]]).first { $0["slug"] as? String == "aengkol-01" }!["detail"] as! String).json")
        var stickers = detail["stickers"] as! [[String: Any]]
        stickers[0]["usage"] = ["en": "When it finally works"]
        detail["stickers"] = stickers
        let dh = origin.putHashed("/data/p/aengkol-01.", detail)
        var base = origin.base
        base["packs"] = (base["packs"] as! [[String: Any]]).map { row in
            var r = row
            if r["slug"] as? String == "aengkol-01" { r["detail"] = dh }
            return r
        }
        let bh = origin.putHashed("/data/b.", base)
        origin.updateRoot { $0["base"] = bh }
        origin.state.withLock { $0.status["/data/p/aengkol-01.\(dh).json"] = 500 }
        changed = await client.refresh()
        XCTAssertTrue(changed)
        XCTAssertNotEqual(storage.get("https://stickers.test|kw2:root"), oldRoot)
        let stale = try await client.get("aengkol-01-01")
        XCTAssertEqual(stale?.title, "Woohoo!")
        XCTAssertNil(stale?.usage)
        origin.state.withLock { $0.status.removeAll() }
        _ = await client.refresh()
        let fresh = try await client.get("aengkol-01-01")
        XCTAssertEqual(fresh?.usage, "When it finally works")
    }

    func testSearchPagingNeverOverflows() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "en")
        let all = try await client.search("love").map(\.id)
        XCTAssertGreaterThan(all.count, 2)
        let rest = try await client.search("love", options: SearchOptions(limit: Int.max, offset: 1)).map(\.id)
        XCTAssertEqual(rest, Array(all.dropFirst()))
        let huge = try await client.search("love", options: SearchOptions(limit: Int.max, offset: Int.max)).map(\.id)
        XCTAssertEqual(huge, [])
        let negative = try await client.search("love", options: SearchOptions(limit: -5, offset: -3)).map(\.id)
        XCTAssertEqual(negative, [])
        let negOffset = try await client.search("love", options: SearchOptions(limit: 2, offset: Int.min)).map(\.id)
        XCTAssertEqual(negOffset, Array(all.prefix(2)))
    }

    func testWithdrawnBodyMustMatchTheRootHash() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage)
        _ = try await client.get("aengkol-01-01")
        let oldRoot = storage.get("https://stickers.test|kw2:root")
        // A cache answers the old body for the new hash: refused, the root is not switched.
        origin.updateRoot { $0["withdrawn"] = sha16(jsonData(["v": 1, "stickers": ["aengkol-01-01"], "packs": [], "variants": []])) }
        var changed = await client.refresh()
        XCTAssertFalse(changed)
        XCTAssertEqual(storage.get("https://stickers.test|kw2:root"), oldRoot)
        XCTAssertFalse(client.isWithdrawn("aengkol-01-01"))
        // The right body arrives: taken, stored with its hash.
        origin.publishWithdrawn(["v": 1, "stickers": ["aengkol-01-01"], "packs": [], "variants": []])
        changed = await client.refresh()
        XCTAssertTrue(changed)
        XCTAssertTrue(client.isWithdrawn("aengkol-01-01"))
        let stored = jsonObject(Data(storage.get("https://stickers.test|kw2:withdrawn")!.utf8))
        XCTAssertEqual(stored["h"] as? String, origin.root["withdrawn"] as? String)

        // A store that lost its withdrawn file gets it back on the next check, even on a 304.
        storage.delete("https://stickers.test|kw2:withdrawn")
        let again = makeClient(origin, storage: storage)
        _ = await again.refresh()
        XCTAssertNotNil(storage.get("https://stickers.test|kw2:withdrawn"))
    }

    func testOfflineLanguageChangeKeepsAnyHeldLanguageFile() async throws {
        let origin = FakeOrigin()
        let device = LockedBox(["de-DE"])
        let client = makeClient(origin, lang: nil, device: device)
        let chips = try await client.emotions()
        XCTAssertEqual(chips.count, 10)
        origin.state.withLock { $0.offline = true }
        device.withLock { $0 = ["ja-JP"] }
        client.onAppForeground()
        _ = await waitUntil { client.lang == "ja" }
        let after = try await client.emotions()
        XCTAssertEqual(after.count, 10, "the held de file keeps answering until ja can be fetched")
        let found = try await client.search("liebe")
        XCTAssertFalse(found.isEmpty)
    }

    func testDrawFallsBackToTheBaseThumbnailWhenTheDetailCannotBeFetched() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin)
        _ = try await client.draw("aengkol-01-01")
        let detailHash = (origin.base["packs"] as! [[String: Any]]).first { $0["slug"] as? String == "jureunat-01" }!["detail"] as! String
        origin.state.withLock { $0.status["/data/p/jureunat-01.\(detailHash).json"] = 500 }
        let drawn = try await client.draw("jureunat-01-03")
        XCTAssertEqual(drawn?.files.map(\.preset), ["thumb"])
        XCTAssertTrue(drawn?.files.first?.url.hasPrefix("https://stickers.test/media/jureunat-01/") == true)
        let got = try await client.get("jureunat-01-03")
        XCTAssertEqual(got?.files.map(\.preset), ["thumb"], "get keeps going with the base thumbnail too")
        XCTAssertEqual(got?.title, "So excited!")
    }

    func testRecentTabAndPrefetchStayLight() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage)
        _ = try await client.draw("aengkol-01-01")
        client.recordRecent("jureunat-01-02")
        client.recordRecent("bongkkori-01-05")
        origin.resetLog()
        let recent = await client.recentStickers()
        XCTAssertEqual(recent.map(\.id), ["bongkkori-01-05", "jureunat-01-02"])
        XCTAssertEqual(recent.first?.files.map(\.preset), ["thumb"])
        XCTAssertEqual(origin.paths, [], "the recent tab is built from the base rows")

        // Offline restart: still there.
        origin.state.withLock { $0.offline = true }
        let offline = makeClient(origin, storage: storage)
        let offRecent = await offline.recentStickers()
        XCTAssertEqual(offRecent.count, 2)
        origin.state.withLock { $0.offline = false }

        // prefetch: drawing data and one thumbnail per sticker, never a language file.
        origin.resetLog()
        await client.prefetch(["jureunat-01-02", "jureunat-01-03"])
        XCTAssertEqual(origin.count(prefix: "/data/l/"), 0)
        XCTAssertEqual(origin.count(prefix: "/data/p/jureunat-01."), 1)
        XCTAssertEqual(origin.paths.filter { $0.hasPrefix("/media/") }.count, 2)
        XCTAssertTrue(origin.paths.filter { $0.hasPrefix("/media/") }.allSatisfy { $0.contains(".s.") })
    }

    func testRootWithoutAnObjectForLangsIsRefused() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin)
        _ = try await client.get("aengkol-01-01")
        origin.updateRoot { $0["langs"] = ["ko", "en"]; $0["base"] = "0000000000000000" }
        let changed = await client.refresh()
        XCTAssertFalse(changed)
        let still = try await client.get("aengkol-01-01")
        XCTAssertEqual(still?.title, "Woohoo!")
    }

    func testLanguageUseSurvivesARestartAndOldFilesLeave() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        _ = try await makeClient(origin, storage: storage, lang: nil, device: LockedBox(["en-US"])).search("love")
        XCTAssertNotNil(storage.get("https://stickers.test|kw2:lang:en"))
        let device = LockedBox(["en-US"])
        let client = makeClient(origin, storage: storage, lang: nil, device: device)
        _ = try await client.draw("aengkol-01-01")
        origin.resetLog()
        device.withLock { $0 = ["ja-JP"] }
        client.onAppForeground()
        let fetched = await waitUntil { origin.count(prefix: "/data/l/ja.") == 1 }
        XCTAssertTrue(fetched, "after a restart the device still counts as using a language file")
        let dropped = await waitUntil { storage.get("https://stickers.test|kw2:lang:en") == nil }
        XCTAssertTrue(dropped, "the old language file leaves once the new one is in")
    }

    func testPicturePauseIgnoresAClockThatWentBack() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        let drawnFirst = try await client.draw("aengkol-01-01")
        let asset = try XCTUnwrap(drawnFirst)
        let url = asset.files[0].url
        let path = URL(string: url)!.path
        origin.state.withLock {
            $0.status[path] = 429
            $0.responseHeaders[path] = ["Retry-After": "30"]
        }
        _ = try? await client.loadMediaData(url: url)
        origin.state.withLock { $0.status.removeAll() }
        clock.advance(-3 * 24 * 3600)
        let data = try await client.loadMediaData(url: url)
        XCTAssertFalse(data.isEmpty)
    }

    func testSheetFrameTableBecomesAnAddress() {
        let raw: [String: Any] = [
            "id": "v_sheet", "creatorId": "u", "stickerId": "bongkkori-01-02",
            "files": [
                "motion": ["f": "AcWSpfZD", "w": 360, "h": 360],
                "sheet": ["f": "AcWSpfZD", "w": 1440, "h": 360, "frames": 4, "cols": 4, "json": "media/variants/abc.json"],
            ],
        ]
        let v = KwayriVariants.toVariant(raw: raw, stickerId: "bongkkori-01-02", origin: "https://stickers.test")
        XCTAssertEqual(v.files.sheet?.frames, 4)
        XCTAssertEqual(v.files.sheet?.json, "https://stickers.test/media/variants/abc.json")
        XCTAssertNil(v.files.motion?.json)
    }

    func testBrokenJSONAnd500KeepLastGood() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin)
        _ = try await client.get("aengkol-01-01")
        let published = publishNewCatalog(origin, corruptBase: false)
        // Broken bytes for the new base.
        origin.state.withLock { $0.corrupt.insert("/data/b.\(published.base).json") }
        var refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        // 500 for it.
        origin.state.withLock {
            $0.corrupt.removeAll()
            $0.status["/data/b.\(published.base).json"] = 500
        }
        refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        // Broken root JSON.
        origin.state.withLock {
            $0.status.removeAll()
            $0.corrupt.insert("/data/version.json")
        }
        refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.collection.name, "Drama Queen Peacock")
    }

    func testRequestTimeLimitCoversTheBody() async throws {
        let origin = FakeOrigin()
        let base = "/data/b.\(origin.root["base"] as! String).json"
        origin.state.withLock { $0.stall.insert(base) }
        let client = makeClient(origin, requestTimeout: 0.3, rootTimeout: 0.3)
        let started = Date()
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("expected network")
        } catch KwayriError.network {}
        XCTAssertLessThan(Date().timeIntervalSince(started), 3)

        // A stalled root ends too.
        origin.state.withLock {
            $0.stall = ["/data/version.json"]
        }
        let started2 = Date()
        let refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        XCTAssertLessThan(Date().timeIntervalSince(started2), 3)
    }

    func testLanguageFile404FallsAlongTheChainThenToIds() async throws {
        let origin = FakeOrigin()
        let root = origin.root
        let langs = root["langs"] as! [String: Any]
        origin.state.withLock { $0.status["/data/l/ja.\(langs["ja"] as! String).json"] = 404 }
        let client = makeClient(origin, lang: "ja")
        let found = try await client.search("love").map(\.id)
        XCTAssertEqual(found.first, "jureunat-01-01", "ja missing → next in chain (en)")
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.lang, "en")

        // Every language file fails: search finds nothing, get and draw keep going with the detail's labels.
        let dead = FakeOrigin()
        dead.state.withLock { s in
            for (code, h) in langs { s.status["/data/l/\(code).\(h as! String).json"] = 404 }
        }
        let none = makeClient(dead, lang: "ja")
        let empty = try await none.search("love")
        XCTAssertEqual(empty, [])
        let fetched5 = try await none.get("aengkol-01-01")
        let bare = try XCTUnwrap(fetched5)
        XCTAssertEqual(bare.title, "やったー！")
        XCTAssertEqual(bare.lang, "ja")
        XCTAssertEqual(bare.keywords, [])
        XCTAssertFalse(bare.files.isEmpty)
        let chips = try await none.emotions()
        XCTAssertEqual(chips, [])
    }

    func testLanguageChangeInSessionFetchesOnlyTheNewLanguageFile() async throws {
        let origin = FakeOrigin()
        let device = LockedBox(["ko-KR"])
        let client = makeClient(origin, lang: nil, device: device)
        XCTAssertEqual(client.lang, "ko")
        let ko = try await client.search("사랑").map(\.id)
        XCTAssertEqual(ko.first, "jureunat-01-01")
        let notified = LockedBox(0)
        client.subscribe { change in if change == .update { notified.withLock { $0 += 1 } } }
        origin.resetLog()

        device.withLock { $0 = ["en-US"] }
        client.onAppForeground()
        let switched = await waitUntil { client.lang == "en" && origin.count(prefix: "/data/l/en.") == 1 }
        XCTAssertTrue(switched)
        XCTAssertGreaterThanOrEqual(notified.current, 1)
        _ = await waitUntil { !origin.paths.isEmpty }
        XCTAssertEqual(origin.paths.filter { !$0.hasPrefix("/data/l/") }, [], "base and root are not fetched again")
        let en = try await client.search("love").map(\.id)
        XCTAssertEqual(en.first, "jureunat-01-01")
        let title = try await client.get("aengkol-01-01")?.title
        XCTAssertEqual(title, "Woohoo!")

        // setLang changes it in place too.
        client.setLang("ja")
        let ja = await waitUntil { client.lang == "ja" && origin.count(prefix: "/data/l/ja.") == 1 }
        XCTAssertTrue(ja)
        let jaTitle = try await client.get("bongkkori-01-02")?.title
        XCTAssertEqual(jaTitle, "ぎゅーして！")
    }

    func testOldLanguageFilesDropWhenTheRootStopsListingThem() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage, lang: "ja")
        _ = try await client.search("love")
        XCTAssertNotNil(storage.get("https://stickers.test|kw2:lang:ja"))
        origin.updateRoot { r in
            var langs = r["langs"] as! [String: Any]
            langs.removeValue(forKey: "ja")
            r["langs"] = langs
        }
        let changed = await client.refresh()
        XCTAssertTrue(changed)
        XCTAssertEqual(client.lang, "en")
        _ = try await client.search("love")
        XCTAssertNil(storage.get("https://stickers.test|kw2:lang:ja"))
        XCTAssertNotNil(storage.get("https://stickers.test|kw2:lang:en"))
    }

    func testOnlyAnOldKw1CacheIsIgnoredAndRemoved() async throws {
        let dir = tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let kv = FileKwayriStorage(dir: dir.appendingPathComponent("kv", isDirectory: true))
        kv.set("kw1:version", value: #"{"checkedAt":1,"version":{"v":1,"catalog":"x"}}"#)
        kv.set("kw1:index", value: #"{"h":"x","at":1,"data":{"stickers":[]}}"#)
        kv.set("kw1:pack:aengkol-01", value: #"{"h":"x","at":1,"data":{"slug":"aengkol-01","stickers":[]}}"#)
        let origin = FakeOrigin(origin: KwayriConfig.defaultOrigin)
        let client = KwayriClient(
            cacheDir: dir,
            config: KwayriConfig(lang: "en"),
            transport: origin,
            jitter: 0,
            deviceLanguages: { ["en"] }
        )
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.title, "Woohoo!")
        XCTAssertEqual(origin.count("/data/version.json"), 1)
        let names = (try? FileManager.default.contentsOfDirectory(atPath: dir.appendingPathComponent("kv").path)) ?? []
        XCTAssertFalse(names.contains { $0.hasPrefix("kw1_") }, "old kw1 files are removed: \(names)")
        XCTAssertTrue(names.contains { $0.hasPrefix("kw2_root") })
    }

    func testStorageWriteFailureKeepsWorkingInMemory() async throws {
        let dir = tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        // "kv" is a file, so the store cannot be written at all.
        FileManager.default.createFile(atPath: dir.appendingPathComponent("kv").path, contents: Data("x".utf8))
        let origin = FakeOrigin(origin: KwayriConfig.defaultOrigin)
        let client = KwayriClient(
            cacheDir: dir,
            config: KwayriConfig(lang: "en"),
            transport: origin,
            jitter: 0,
            deviceLanguages: { ["en"] }
        )
        let asset = try await client.get("aengkol-01-01")
        XCTAssertEqual(asset?.title, "Woohoo!")
        let found = try await client.search("love")
        XCTAssertFalse(found.isEmpty)
        origin.resetLog()
        _ = try await client.get("aengkol-01-02")
        _ = try await client.search("hug")
        XCTAssertEqual(origin.paths, [], "memory answers after failed writes")
    }

    func testUnsupportedRootWarnsOnceAndChecksAgainLater() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let logs = LockedBox<[String]>([])
        let client = makeClient(origin, clock: clock, logs: logs)
        _ = try await client.get("aengkol-01-01")
        let good = origin.root
        origin.updateRoot { $0["v"] = 3 }
        var refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        XCTAssertEqual(logs.current.filter { $0.contains("data/version.json v=3 is not delivery format 2") }.count, 1)
        let still = try await client.get("aengkol-01-01")
        XCTAssertEqual(still?.title, "Woohoo!")

        // Not stopped for good: a rolled-back (and changed) v2 root is taken on the next check.
        _ = publishNewCatalog(origin, corruptBase: false)
        origin.updateRoot { $0["v"] = good["v"] }
        refreshed = await client.refresh()
        XCTAssertTrue(refreshed)
        let names = try await client.collections().map(\.name)
        XCTAssertTrue(names.contains("Peacock v2"))
    }

    func testPicture429PausesThatOriginsPictures() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        let fetched6 = try await client.get("aengkol-01-01")
        let asset = try XCTUnwrap(fetched6)
        let url = asset.files[0].url
        let path = URL(string: url)!.path
        origin.state.withLock {
            $0.status[path] = 429
            $0.responseHeaders[path] = ["Retry-After": "30"]
        }
        do {
            _ = try await client.loadMediaData(url: url)
            XCTFail("expected rateLimited")
        } catch KwayriError.rateLimited {}
        let other = asset.files[1].url
        do {
            _ = try await client.loadMediaData(url: other)
            XCTFail("expected rateLimited")
        } catch KwayriError.rateLimited {}
        XCTAssertEqual(origin.count(prefix: "/media/"), 1, "paused: no request per scroll")
        origin.state.withLock { $0.status.removeAll() }
        clock.advance(31)
        let data = try await client.loadMediaData(url: other)
        XCTAssertFalse(data.isEmpty)
    }
}

// MARK: - Withdrawn & variants

final class WithdrawnAndVariantTests: XCTestCase {

    func testWithdrawnRefreshPurgesMediaRecentAndThrows() async throws {
        let dir = tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let origin = FakeOrigin(origin: KwayriConfig.defaultOrigin)
        let client = KwayriClient(cacheDir: dir, config: KwayriConfig(lang: "en"), transport: origin, jitter: 0, deviceLanguages: { ["en"] })
        let fetched7 = try await client.get("aengkol-01-01")
        let asset = try XCTUnwrap(fetched7)
        let url = asset.files[0].url
        _ = try await client.loadMediaData(url: url)
        XCTAssertTrue(client.diskMedia?.contains(url) == true)
        client.recordRecent("aengkol-01-01")
        client.recordRecent("aengkol-01-02")
        XCTAssertEqual(client.recentIds(), ["aengkol-01-02", "aengkol-01-01"])

        origin.publishWithdrawn(["v": 1, "stickers": ["aengkol-01-01"], "packs": [], "variants": []])
        let refreshed = await client.refresh()
        XCTAssertTrue(refreshed)
        XCTAssertTrue(client.isWithdrawn("aengkol-01-01"))
        XCTAssertFalse(client.diskMedia?.contains(url) == true)
        XCTAssertEqual(client.recentIds(), ["aengkol-01-02"])
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("expected withdrawn")
        } catch KwayriError.withdrawn(let id) {
            XCTAssertEqual(id, "aengkol-01-01")
        }
        let found = try await client.search("yay").map(\.id)
        XCTAssertFalse(found.contains("aengkol-01-01"))

        // A withdrawn pack disappears from collections and its detail cache.
        origin.publishWithdrawn(["v": 1, "stickers": [], "packs": ["aengkol-01"], "variants": []])
        _ = await client.refresh()
        let cols = try await client.collections().map(\.id)
        XCTAssertFalse(cols.contains("aengkol-01"))
        let col = try await client.collection("aengkol-01")
        XCTAssertNil(col)
    }

    func testVariantsDecodeCodesBestOrderAndResolve() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "en")
        let list = await client.variants("bongkkori-01-02")
        XCTAssertEqual(list.map(\.id), ["v_alice_wave", "v_bob_hop", "k-bongkkori-01-02"])
        XCTAssertTrue(list.allSatisfy { $0.files.motion?.url.hasPrefix("https://stickers.test/media/") == true })
        XCTAssertEqual(list[2].files.motion?.url, "https://stickers.test/media/bongkkori-01/kwayri-bongkkori-01-02.m.abf34bca.webp")
        XCTAssertEqual(list[0].files.once?.preset, "once")
        XCTAssertEqual(list[0].files.poster?.preset, "poster")
        XCTAssertEqual(list[0].creator.handle, "alice")
        XCTAssertNil(list[0].frameDurationsMs)
        XCTAssertEqual(list[2].frameDurationsMs, [120, 180, 400, 180, 230, 800])
        let none = await client.variants("aengkol-01-02")
        XCTAssertEqual(none, [])
        XCTAssertTrue(origin.paths.filter { $0.hasPrefix("/data/variants/") }.allSatisfy { !$0.contains("?") })

        let best = await client.resolveVariant("bongkkori-01-02")
        XCTAssertEqual(best, "v_alice_wave")
        let byBob = await client.resolveVariant("bongkkori-01-02", animate: .best, by: "u_bob")
        XCTAssertEqual(byBob, "v_bob_hop")
        let gone = await client.resolveVariant("bongkkori-01-02", animate: "v_gone")
        XCTAssertNil(gone)
        for _ in 0..<10 {
            let next = await client.resolveVariant("bongkkori-01-02", animate: .random, previousVariantId: "v_alice_wave")
            XCTAssertNotEqual(next, "v_alice_wave")
        }
        let fetched8 = try await client.get("bongkkori-01-02")
        let asset = try XCTUnwrap(fetched8)
        let fetched9 = await client.variant("bongkkori-01-02", variantId: "v_alice_wave")
        let alice = try XCTUnwrap(fetched9)
        XCTAssertEqual(withVariant(asset, alice).attribution.text, "AI sticker by Kwayri · Animation by @alice")
        XCTAssertEqual(playFile(alice, repeat: 1)?.preset, "once")

        // A plain draw does not load variants.
        let plain = FakeOrigin()
        _ = try await makeClient(plain).draw("aengkol-01-01")
        XCTAssertEqual(plain.count(prefix: "/data/variants/"), 0)
    }

    func testWithdrawnVariantIsNeverOffered() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin)
        _ = await client.variants("bongkkori-01-02")
        origin.publishWithdrawn(["v": 1, "stickers": [], "packs": [], "variants": ["v_alice_wave"]])
        let refreshed = await client.refresh()
        XCTAssertTrue(refreshed)
        XCTAssertTrue(client.isVariantWithdrawn("v_alice_wave"))
        let best = await client.resolveVariant("bongkkori-01-02")
        XCTAssertEqual(best, "v_bob_hop")
        let specific = await client.resolveVariant("bongkkori-01-02", animate: "v_alice_wave")
        XCTAssertNil(specific)
    }

    func testVariantRefreshUpdatesChangedManifestAndDropsRemoved() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage)
        let first = await client.resolveVariant("aengkol-01-01")
        XCTAssertEqual(first, "v_bob_spin")

        var manifest = origin.file("/data/variants/aengkol-01-01/7488cd6c2b07793a.json")
        var variants = manifest["variants"] as! [[String: Any]]
        variants[0]["id"] = "v_two"
        manifest["variants"] = variants
        manifest["bestVariantId"] = "v_two"
        let m = origin.putHashed("/data/variants/aengkol-01-01/", manifest)
        var index = origin.file("/data/variants/index.af72d5b6921284fa.json")
        var entries = index["stickers"] as! [String: Any]
        entries["aengkol-01-01"] = ["revision": 3, "manifest": m, "count": 1, "best": "v_two"]
        index["stickers"] = entries
        let ih = origin.putHashed("/data/variants/index.", index)
        origin.updateRoot { $0["variants"] = ih }
        var changed = await client.refresh()
        XCTAssertTrue(changed)
        let second = await client.resolveVariant("aengkol-01-01")
        XCTAssertEqual(second, "v_two")

        entries.removeValue(forKey: "aengkol-01-01")
        index["stickers"] = entries
        let ih2 = origin.putHashed("/data/variants/index.", index)
        origin.updateRoot { $0["variants"] = ih2 }
        changed = await client.refresh()
        XCTAssertTrue(changed)
        let third = await client.resolveVariant("aengkol-01-01")
        XCTAssertNil(third)
        XCTAssertNil(storage.get("https://stickers.test|kw2:variant:aengkol-01-01"))
    }

    func testRemovedPackDetailIsDropped() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage)
        _ = try await client.get("bongkkori-01-01")
        XCTAssertNotNil(storage.get("https://stickers.test|kw2:pack:bongkkori-01"))
        var base = origin.base
        base["packs"] = (base["packs"] as! [[String: Any]]).filter { $0["slug"] as? String != "bongkkori-01" }
        base["stickers"] = (base["stickers"] as! [[String: Any]]).filter { !(($0["id"] as? String) ?? "").hasPrefix("bongkkori-01") }
        let h = origin.putHashed("/data/b.", base)
        origin.updateRoot { $0["base"] = h }
        let changed = await client.refresh()
        XCTAssertTrue(changed)
        XCTAssertNil(storage.get("https://stickers.test|kw2:pack:bongkkori-01"))
        let gone = try await client.get("bongkkori-01-01")
        XCTAssertNil(gone)
    }

    func testCorruptImageBodyIsNeverCachedAndRecoversOnValidResponse() async throws {
        let dir = tempDir()
        defer { try? FileManager.default.removeItem(at: dir) }
        let origin = FakeOrigin(origin: KwayriConfig.defaultOrigin)
        let client = KwayriClient(cacheDir: dir, config: KwayriConfig(lang: "en"), transport: origin, jitter: 0, deviceLanguages: { ["en"] })
        let maybeAsset = try await client.get("aengkol-01-01")
        let asset = try XCTUnwrap(maybeAsset)
        let url = asset.files[0].url
        let path = URL(string: url)!.path

        // Seed corrupt bytes into disk cache beforehand: loadMediaData must reject and delete it, then fetch HTML 200 which also fails.
        client.diskMedia?.put(url, data: Data("not an image".utf8))
        XCTAssertTrue(client.diskMedia?.contains(url) == true)
        origin.state.withLock { $0.mediaOverride[path] = Data("<html><body>Captive Portal</body></html>".utf8) }
        do {
            _ = try await client.loadMediaData(url: url)
            XCTFail("HTML 200 body must be rejected")
        } catch KwayriError.invalidResponse {}
        XCTAssertNil(client.cachedMediaData(url: url), "corrupt body must not remain in cache")
        XCTAssertFalse(client.diskMedia?.contains(url) == true, "existing corrupt disk cache entry must be purged")

        // Next response is valid WebP -> succeeds and caches.
        origin.state.withLock { _ = $0.mediaOverride.removeValue(forKey: path) }
        let valid = try await client.loadMediaData(url: url)
        XCTAssertTrue(KwayriClient.isValidImageData(valid))
        XCTAssertTrue(client.diskMedia?.contains(url) == true)
        XCTAssertEqual(client.cachedMediaData(url: url), valid)
    }

    func testLanguageUpgradeFailureKeepsServingLanguageAndDoesNotSwitchToEnglish() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let client = makeClient(origin, storage: storage, lang: "ko")
        let maybeKoBefore = try await client.get("aengkol-01-01")
        let koBefore = try XCTUnwrap(maybeKoBefore)
        XCTAssertEqual(koBefore.lang, "ko")
        let koKey = "https://stickers.test|kw2:lang:ko"
        let enKey = "https://stickers.test|kw2:lang:en"
        XCTAssertNotNil(storage.get(koKey))
        client.close()

        // Point stored root at a new ko hash that returns 500, while en is 200.
        // Opening a new client triggers languageFile() -> serving old "ko" + upgradeLanguageInBackground().
        var nextKo = origin.lang("ko")
        var packs = nextKo["packs"] as! [String: Any]
        packs["aengkol-01"] = "새 공작"
        nextKo["packs"] = packs
        let newKoHash = origin.putHashed("/data/l/ko.", nextKo)
        origin.state.withLock { $0.status["/data/l/ko.\(newKoHash).json"] = 500 }

        var storedRootWrap = jsonObject(Data(storage.get("https://stickers.test|kw2:root")!.utf8))
        var storedRootData = storedRootWrap["data"] as! [String: Any]
        var storedLangs = storedRootData["langs"] as! [String: Any]
        storedLangs["ko"] = newKoHash
        storedRootData["langs"] = storedLangs
        storedRootWrap["data"] = storedRootData
        storage.set("https://stickers.test|kw2:root", value: String(data: jsonData(storedRootWrap), encoding: .utf8)!)

        origin.resetLog()
        let reopened = makeClient(origin, storage: storage, lang: "ko")
        let maybeServed = try await reopened.get("aengkol-01-01")
        let served = try XCTUnwrap(maybeServed)
        XCTAssertEqual(served.lang, "ko")
        let triedKo = await waitUntil { origin.count("/data/l/ko.\(newKoHash).json") == 1 }
        XCTAssertTrue(triedKo)
        // Give background task time to finish (if broken, it would fetch en and delete ko).
        try await Task.sleep(nanoseconds: 150_000_000)
        XCTAssertEqual(origin.count(prefix: "/data/l/en."), 0, "must not fall through to English when serving ko fails to upgrade")
        XCTAssertNotNil(storage.get(koKey), "existing ko language file must not be deleted")
        XCTAssertNil(storage.get(enKey), "en language file must not be downloaded")
        let maybeAfter = try await reopened.get("aengkol-01-01")
        let after = try XCTUnwrap(maybeAfter)
        XCTAssertEqual(after.lang, "ko")
        reopened.close()
    }

    func testSubscriptionDistinguishesUpdateAndRecent() async throws {
        let origin = FakeOrigin()
        let client = makeClient(origin, lang: "en")
        _ = try await client.get("aengkol-01-01")
        let events = LockedBox<[KwayriChange]>([])
        client.subscribe { change in events.withLock { $0.append(change) } }

        client.recordRecent("aengkol-01-01")
        XCTAssertEqual(events.current, [.recent], "recordRecent must emit .recent only")

        events.withLock { $0.removeAll() }
        client.setLang("ko")
        let gotUpdate = await waitUntil { events.current.contains(.update) }
        XCTAssertTrue(gotUpdate)
        XCTAssertFalse(events.current.contains(.recent))
        client.close()
    }

    func testForLangReusesDerivedClientWithKoreanChipsSearchAndPackNames() async throws {
        let origin = FakeOrigin()
        let en = makeClient(origin, lang: "en", key: "kw_pk_test")
        XCTAssertTrue(en.forLang(nil) === en)
        XCTAssertTrue(en.forLang("en") === en)
        XCTAssertTrue(en.forLang("en-US") === en)

        let ko = en.forLang("ko")
        XCTAssertTrue(ko !== en)
        XCTAssertTrue(en.forLang("ko") === ko, "same derived client reused")
        XCTAssertTrue(en.forLang("ko-KR") === ko, "normalized tag reuses derived client")
        XCTAssertEqual(ko.origin, en.origin)
        XCTAssertEqual(ko.config.key, en.config.key)
        XCTAssertEqual(ko.lang, "ko")

        let chips = try await ko.emotions()
        XCTAssertEqual(chips.first?.label, "고마워")
        let hits = try await ko.search("사랑해")
        XCTAssertFalse(hits.isEmpty)
        let koCols = try await ko.collections()
        let enCols = try await en.collections()
        XCTAssertEqual(en.lang, "en")
        XCTAssertNotEqual(koCols.first?.name, enCols.first?.name)
        en.close()
    }

    /// R46 (red team round 2, C#3): a picker-language view records into the app client's one recent list and both hear it.
    func testForLangViewSharesRecentListAndImageCachesWithItsParent() async throws {
        let origin = FakeOrigin()
        let storage = MemoryStorage()
        let en = makeClient(origin, storage: storage, lang: "en")
        let ko = en.forLang("ko")
        let koHits = try await ko.search("사랑해")
        let picked = try XCTUnwrap(koHits.first).id
        let enHits = try await en.search("love")
        XCTAssertFalse(enHits.isEmpty)
        let enHeard = LockedBox<[KwayriChange]>([])
        let koHeard = LockedBox<[KwayriChange]>([])
        en.subscribe { c in if c == .recent { enHeard.withLock { $0.append(c) } } }
        ko.subscribe { c in if c == .recent { koHeard.withLock { $0.append(c) } } }

        ko.recordRecent(picked)
        XCTAssertEqual(en.recentIds(), [picked], "the app client sees the pick")
        let enRecent = await en.recentStickers()
        XCTAssertEqual(enRecent.map(\.id), [picked])
        XCTAssertEqual(enHeard.current, [.recent])
        XCTAssertEqual(koHeard.current, [.recent])

        en.recordRecent("aengkol-01-01")
        XCTAssertEqual(ko.recentIds(), ["aengkol-01-01", picked], "the view sees the app client's pick")
        XCTAssertEqual(koHeard.current, [.recent, .recent])
        en.close()

        // One list on the device: a restarted app client reads both picks.
        let again = makeClient(origin, storage: storage, lang: "en")
        let againHits = try await again.search("love")
        XCTAssertFalse(againHits.isEmpty)
        XCTAssertEqual(again.recentIds(), ["aengkol-01-01", picked])
        again.close()
    }

    func testFetchSingleRechecksWithdrawnAfterUnknownPackCheckAndInPackFallback() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, clock: clock)
        _ = try await client.draw("aengkol-01-01")

        // Server withdraws a sticker from a pack not in the client's old base.
        origin.publishWithdrawn(["v": 1, "stickers": ["newpack-01-01"], "packs": [], "variants": []])
        clock.advance(11 * 60)
        do {
            _ = try await client.get("newpack-01-01")
            XCTFail("expected withdrawn after unknown-pack recheck")
        } catch KwayriError.withdrawn(let id) {
            XCTAssertEqual(id, "newpack-01-01")
        }

        // Pack detail fails with 500 while sticker becomes withdrawn -> catch branch must throw withdrawn, not return base thumb.
        let detailHash = (origin.base["packs"] as! [[String: Any]]).first { $0["slug"] as? String == "jureunat-01" }!["detail"] as! String
        origin.state.withLock { $0.status["/data/p/jureunat-01.\(detailHash).json"] = 500 }
        origin.publishWithdrawn(["v": 1, "stickers": ["jureunat-01-03"], "packs": [], "variants": []])
        _ = await client.refresh()
        do {
            _ = try await client.get("jureunat-01-03")
            XCTFail("expected withdrawn")
        } catch KwayriError.withdrawn(let id) {
            XCTAssertEqual(id, "jureunat-01-03")
        }
        client.close()
    }

    func testRefreshClearsFileBackoffImmediately() async throws {
        let origin = FakeOrigin()
        let clock = TestClock()
        let client = makeClient(origin, lang: "ko", clock: clock)
        let koPath = "/data/l/ko.\((origin.root["langs"] as! [String: String])["ko"]!).json"
        origin.state.withLock { $0.status[koPath] = 500 }

        // Initial fetch caches base + falls back on failed ko (puts koPath into 60s failedUntil).
        let first = try await client.get("aengkol-01-01")
        XCTAssertNotNil(first)
        XCTAssertEqual(origin.count(koPath), 1)

        // Restore server; before 60s passes, refresh() clears failedUntil so ko reloads immediately.
        origin.state.withLock { $0.status.removeAll() }
        _ = await client.refresh()
        let after = try await client.get("aengkol-01-01")
        XCTAssertEqual(after?.lang, "ko")
        XCTAssertGreaterThanOrEqual(origin.count(koPath), 2)
        client.close()
    }
}
