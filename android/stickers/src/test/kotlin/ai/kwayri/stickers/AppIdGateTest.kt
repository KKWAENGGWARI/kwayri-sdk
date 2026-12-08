package ai.kwayri.stickers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections

class AppIdGateTest {
    private val appId = "kw_app_ValidTestId000000001"
    private val pkg = "com.example.chatapp"

    private fun makeClient(
        server: FixtureServer,
        config: KwayriConfig,
        packageName: String? = pkg,
        isDebugBuild: Boolean = false,
        logs: MutableList<String> = Collections.synchronizedList(ArrayList())
    ) = KwayriClient(
        cacheDir = null,
        config = config,
        transport = server.transport,
        clock = { 1_000_000L },
        logger = { logs.add(it) },
        jitter = 0.0,
        packageName = packageName,
        isDebugBuild = isDebugBuild
    )

    @Test
    fun releaseWithoutAppIdThrowsAppIdRequiredWithoutNetwork() {
        val server = FixtureServer()
        val client = makeClient(
            server = server,
            config = KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage()),
            isDebugBuild = false
        )
        try {
            client.getSync("aengkol-01-01")
            fail("Expected APP_ID_REQUIRED")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.APP_ID_REQUIRED, e.code)
            assertTrue(e.message!!.contains("platform.kwayri.ai/console"))
        }
        assertEquals(emptyList<String>(), server.paths())
        client.close()
    }

    @Test
    fun debugWithoutAppIdWorksAndWarnsOnce() {
        val server = FixtureServer()
        val logs = Collections.synchronizedList(ArrayList<String>())
        val client = makeClient(
            server = server,
            config = KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage()),
            isDebugBuild = true,
            logs = logs
        )
        assertNotNull(client.getSync("aengkol-01-01"))
        assertNotNull(client.getSync("aengkol-01-01"))
        assertEquals("/data/version.json", server.paths().first())
        assertEquals(1, logs.count { it.contains("no appId") })
        client.close()
    }

    @Test
    fun withAppIdSendsAppAndPkgQueryParams() {
        val server = FixtureServer()
        val client = makeClient(
            server = server,
            config = KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage(), appId = appId),
            packageName = pkg,
            isDebugBuild = false
        )
        assertNotNull(client.getSync("aengkol-01-01"))
        assertEquals("/data/version.json?app=$appId&pkg=$pkg", server.paths().first())
        client.close()
    }

    @Test
    fun edge403FailsClosedAndRecoversOnRestore() {
        val server = FixtureServer()
        server.overrides["/data/version.json"] = {
            HttpResponse(403, """{"error":"APP_ID_INVALID"}""".toByteArray(Charsets.UTF_8))
        }
        val client = makeClient(
            server = server,
            config = KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage(), appId = appId),
            isDebugBuild = false
        )
        try {
            client.getSync("aengkol-01-01")
            fail("Expected APP_ID_INVALID")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.APP_ID_INVALID, e.code)
        }

        // Restore -> refresh() clears error and succeeds
        server.overrides.remove("/data/version.json")
        assertTrue(client.refreshSync())
        assertNotNull(client.getSync("aengkol-01-01"))

        // Suspended later -> refreshSync returns false, subsequent reads throw APP_SUSPENDED
        server.overrides["/data/version.json"] = {
            HttpResponse(403, """{"error":"APP_SUSPENDED"}""".toByteArray(Charsets.UTF_8))
        }
        assertFalse(client.refreshSync())
        try {
            client.getSync("aengkol-01-01")
            fail("Expected APP_SUSPENDED")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.APP_SUSPENDED, e.code)
        }

        // Origin/package denied -> APP_ORIGIN_DENIED
        server.overrides["/data/version.json"] = {
            HttpResponse(403, """{"error":"APP_ORIGIN_DENIED"}""".toByteArray(Charsets.UTF_8))
        }
        assertFalse(client.refreshSync())
        try {
            client.getSync("aengkol-01-01")
            fail("Expected APP_ORIGIN_DENIED")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.APP_ORIGIN_DENIED, e.code)
        }

        // Restored again (304) -> recovers
        server.overrides.remove("/data/version.json")
        client.refreshSync()
        assertNotNull(client.getSync("aengkol-01-01"))
        client.close()
    }

    @Test
    fun server5xxFailsOpenWithCachedCatalog() {
        val server = FixtureServer()
        val client = makeClient(
            server = server,
            config = KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage(), appId = appId),
            isDebugBuild = false
        )
        assertNotNull(client.getSync("aengkol-01-01"))
        server.overrides["/data/version.json"] = { HttpResponse(503, ByteArray(0)) }
        assertFalse(client.refreshSync())
        assertNotNull(client.getSync("aengkol-01-01"))
        client.close()
    }
}
