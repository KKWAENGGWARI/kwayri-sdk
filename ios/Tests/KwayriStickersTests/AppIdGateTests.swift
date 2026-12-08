import XCTest
@testable import KwayriStickers

final class AppIdGateTests: XCTestCase {
    private let appId = "kw_app_ValidTestId000000001"
    private let bundleId = "com.example.chatapp"

    private final class GatedTransport: KwayriHTTPTransport, @unchecked Sendable {
        let base: FakeOrigin
        let gateError = LockedBox<String?>(nil)
        let statusOverride = LockedBox<Int?>(nil)

        init(base: FakeOrigin) {
            self.base = base
        }

        func get(url: URL, headers: [String: String]) async throws -> KwayriHTTPResponse {
            if url.path == "/data/version.json" {
                if let err = gateError.current {
                    base.state.withLock { $0.requests.append(.init(path: url.path, query: url.query, headers: headers)) }
                    let body = Data("{\"error\":\"\(err)\"}".utf8)
                    return KwayriHTTPResponse(statusCode: 403, body: body, headers: ["Content-Type": "application/json"])
                }
                if let status = statusOverride.current {
                    base.state.withLock { $0.requests.append(.init(path: url.path, query: url.query, headers: headers)) }
                    return KwayriHTTPResponse(statusCode: status, body: Data())
                }
            }
            return try await base.get(url: url, headers: headers)
        }
    }

    func testReleaseWithoutAppIdThrowsAppIdRequiredWithoutNetwork() async {
        let origin = FakeOrigin()
        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage(), dev: false),
            transport: origin,
            jitter: 0,
            bundleId: bundleId,
            isDebugBuild: false
        )
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("Expected KwayriError.appIdRequired")
        } catch let err as KwayriError {
            XCTAssertEqual(err, .appIdRequired)
            XCTAssertTrue(err.errorDescription?.contains("platform.kwayri.ai/console") == true)
        } catch {
            XCTFail("Unexpected error: \(error)")
        }
        XCTAssertTrue(origin.state.current.requests.isEmpty)
        client.close()
    }

    func testDebugWithoutAppIdWorksAndWarnsOnce() async throws {
        let origin = FakeOrigin()
        let logs = LockedBox<[String]>([])
        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage(), dev: true),
            transport: origin,
            logger: { msg in logs.withLock { $0.append(msg) } },
            jitter: 0,
            bundleId: bundleId,
            isDebugBuild: true
        )
        let first = try await client.get("aengkol-01-01")
        let second = try await client.get("aengkol-01-01")
        XCTAssertNotNil(first)
        XCTAssertNotNil(second)
        XCTAssertEqual(origin.state.current.requests.first?.path, "/data/version.json")
        XCTAssertNil(origin.state.current.requests.first?.query)
        XCTAssertEqual(logs.current.filter { $0.contains("no appId") }.count, 1)
        client.close()
    }

    func testWithAppIdSendsAppAndBundleQueryParams() async throws {
        let origin = FakeOrigin()
        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage(), appId: appId, dev: false),
            transport: origin,
            jitter: 0,
            bundleId: bundleId,
            isDebugBuild: false
        )
        let asset = try await client.get("aengkol-01-01")
        XCTAssertNotNil(asset)
        XCTAssertEqual(origin.state.current.requests.first?.path, "/data/version.json")
        XCTAssertEqual(origin.state.current.requests.first?.query, "app=\(appId)&bundle=\(bundleId)")
        client.close()
    }

    func testEdge403FailsClosedAndRecoversOnRestore() async throws {
        let origin = FakeOrigin()
        let gated = GatedTransport(base: origin)
        gated.gateError.withLock { $0 = "APP_ID_INVALID" }

        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage(), appId: appId, dev: false),
            transport: gated,
            jitter: 0,
            bundleId: bundleId,
            isDebugBuild: false
        )
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("Expected appIdInvalid")
        } catch let err as KwayriError {
            XCTAssertEqual(err, .appIdInvalid)
        }

        // Restored -> refresh recovers
        gated.gateError.withLock { $0 = nil }
        _ = await client.refresh()
        let asset = try await client.get("aengkol-01-01")
        XCTAssertNotNil(asset)

        // Suspended later -> refresh gets 403 -> subsequent get fails closed with .appSuspended
        gated.gateError.withLock { $0 = "APP_SUSPENDED" }
        let refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("Expected appSuspended")
        } catch let err as KwayriError {
            XCTAssertEqual(err, .appSuspended)
        }

        // Bundle denied -> .appOriginDenied
        gated.gateError.withLock { $0 = "APP_ORIGIN_DENIED" }
        _ = await client.refresh()
        do {
            _ = try await client.get("aengkol-01-01")
            XCTFail("Expected appOriginDenied")
        } catch let err as KwayriError {
            XCTAssertEqual(err, .appOriginDenied)
        }

        // Restored again (304) -> recovers
        gated.gateError.withLock { $0 = nil }
        _ = await client.refresh()
        let recovered = try await client.get("aengkol-01-01")
        XCTAssertNotNil(recovered)
        client.close()
    }

    func testServer5xxFailsOpenWithCachedCatalog() async throws {
        let origin = FakeOrigin()
        let gated = GatedTransport(base: origin)
        let client = KwayriClient(
            cacheDir: nil,
            config: KwayriConfig(lang: "en", origin: origin.originURL, storage: MemoryStorage(), appId: appId, dev: false),
            transport: gated,
            jitter: 0,
            bundleId: bundleId,
            isDebugBuild: false
        )
        let asset = try await client.get("aengkol-01-01")
        XCTAssertNotNil(asset)

        gated.statusOverride.withLock { $0 = 503 }
        let refreshed = await client.refresh()
        XCTAssertFalse(refreshed)
        let cached = try await client.get("aengkol-01-01")
        XCTAssertNotNil(cached)
        client.close()
    }
}
