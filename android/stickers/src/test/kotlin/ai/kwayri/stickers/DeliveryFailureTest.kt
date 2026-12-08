package ai.kwayri.stickers

import android.app.Activity
import android.app.Application
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.Collections
import kotlin.concurrent.thread

/**
 * Delivery v2 behaviour (CACHE.md §3, DELIVERY.md §3): check timing, 304, one-unit swaps, language fallbacks and
 * failure injection. Every case must end in the last good copy or an empty slot — only WITHDRAWN and a first-run
 * NETWORK may reach the app.
 */
class DeliveryFailureTest {

    private fun client(
        server: FixtureServer,
        storage: KwayriStorage? = MemoryStorage(),
        lang: String? = "en",
        now: () -> Long = { NOW },
        tags: () -> List<String> = { listOf("en-US") },
        logs: MutableList<String> = Collections.synchronizedList(ArrayList()),
        cacheDir: File? = null
    ) = KwayriClient(
        cacheDir = cacheDir,
        config = KwayriConfig(lang = lang, origin = ORIGIN, storage = storage, cacheEnabled = storage != null || cacheDir != null),
        transport = server.transport,
        clock = now,
        logger = { logs.add(it) },
        deviceTags = tags,
        jitter = 0.0
    )

    /** Serves [root] as `version.json` with an ETag (304 when it matches). */
    private fun FixtureServer.serveRoot(root: JSONObject) {
        val body = root.toString().toByteArray(Charsets.UTF_8)
        val etag = "\"" + KwayriClient.sha16(body) + "\""
        overrides["/data/version.json"] = { h ->
            if (h["If-None-Match"] == etag) HttpResponse(304, ByteArray(0), mapOf("etag" to etag))
            else HttpResponse(200, body, mapOf("etag" to etag))
        }
    }

    private fun FixtureServer.serve(path: String, text: String, status: Int = 200) {
        overrides[path] = { HttpResponse(status, text.toByteArray(Charsets.UTF_8)) }
    }

    private fun FixtureServer.root(): JSONObject = JSONObject(rootText())

    /** A next catalog: en titles of one sticker changed (new en hash) and the last sticker dropped from base (new base hash). */
    private class NextCatalog(val root: JSONObject, val basePath: String, val baseText: String, val langPath: String, val langText: String)

    private fun FixtureServer.nextCatalog(title: String = "Brand new title"): NextCatalog {
        val base = json("b.")
        val rows = base.getJSONArray("stickers")
        rows.remove(rows.length() - 1)
        val baseText = base.toString()
        val bh = KwayriClient.sha16(baseText.toByteArray(Charsets.UTF_8))
        val en = json("l/en.")
        en.getJSONObject("stickers").getJSONArray("aengkol-01-01").put(0, title)
        val langText = en.toString()
        val lh = KwayriClient.sha16(langText.toByteArray(Charsets.UTF_8))
        val root = root()
        root.put("base", bh)
        root.getJSONObject("langs").put("en", lh)
        return NextCatalog(root, "/data/b.$bh.json", baseText, "/data/l/en.$lh.json", langText)
    }

    private fun FixtureServer.count(prefix: String) = paths().count { it.startsWith(prefix) }

    @Test
    fun firstRunNeedsNoNetworkUntilDataIsUsedThenOnlyRootBaseOneLanguageAndPack() {
        val server = FixtureServer()
        val c = client(server)
        Thread.sleep(150)
        assertEquals("building the client makes no request", emptyList<String>(), server.paths())
        assertNotNull(c.getSync("bongkkori-01-02"))
        val paths = server.paths()
        assertEquals(paths.toString(), listOf("/data/version.json"), paths.filter { it.startsWith("/data/version") })
        assertEquals(1, paths.count { it.startsWith("/data/b.") })
        assertEquals(listOf("/data/l/en.${server.root().getJSONObject("langs").getString("en")}.json"), paths.filter { it.startsWith("/data/l/") })
        assertEquals(1, paths.count { it.startsWith("/data/withdrawn.json?v=") })
        assertEquals(1, paths.count { it.startsWith("/data/p/bongkkori-01.") })
        assertEquals(paths.toString(), 5, paths.size)
        // Search, chips and another sticker of the same pack: no more requests.
        c.searchSync("love")
        c.emotionsSync()
        c.getSync("bongkkori-01-03")
        assertEquals(5, server.paths().size)
        c.close()
    }

    @Test
    fun checksOncePerIntervalWith304AndEtag() {
        val server = FixtureServer()
        var now = NOW
        val storage = MemoryStorage()
        val c = client(server, storage, now = { now })
        c.getSync("aengkol-01-01")
        server.clear()
        now += 23 * HOUR
        c.getSync("aengkol-01-01")
        c.onAppForeground()
        Thread.sleep(150)
        assertEquals("fresh for 24 h: no request", 0, server.count("/data/version.json"))
        now += 2 * HOUR
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { server.count("/data/version.json") == 1 })
        Thread.sleep(100)
        val req = server.requests.first { it.first.endsWith("/data/version.json") }
        assertTrue("sends the stored ETag", req.second["If-None-Match"]?.startsWith("\"") == true)
        assertFalse("never asks for identity encoding", req.second.values.any { it.contains("identity") })
        assertEquals("304: nothing else is fetched", listOf("/data/version.json"), server.paths())
        // The check time moved: no new check right after.
        c.getSync("aengkol-01-01")
        Thread.sleep(100)
        assertEquals(1, server.count("/data/version.json"))
        assertTrue(JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_ROOT]!!).getLong("checkedAt") == now)
        c.close()
    }

    @Test
    fun perDeviceSpreadStretchesTheInterval() {
        val server = FixtureServer()
        var now = NOW
        val c = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage()), server.transport, { now }, {}, { listOf("en") }, 0.1)
        c.getSync("aengkol-01-01")
        server.clear()
        now += 25 * HOUR // < 24 h × 1.1
        c.getSync("aengkol-01-01")
        Thread.sleep(150)
        assertEquals(0, server.count("/data/version.json"))
        now += 2 * HOUR // > 26.4 h
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { server.count("/data/version.json") == 1 })
        c.close()
    }

    @Test
    fun failedCheckWaitsAnHourAnd429WaitsRetryAfter() {
        val server = FixtureServer()
        var now = NOW
        val c = client(server, now = { now })
        c.getSync("aengkol-01-01")
        server.clear()
        server.serve("/data/version.json", "oops", 500)
        now += 25 * HOUR
        assertNotNull("cached answer while the check fails", c.getSync("aengkol-01-01"))
        assertTrue(waitUntil { server.count("/data/version.json") == 1 })
        now += 30 * 60 * 1000L
        c.getSync("aengkol-01-01")
        Thread.sleep(150)
        assertEquals("within an hour after a failure: no retry", 1, server.count("/data/version.json"))
        now += 31 * 60 * 1000L
        server.overrides["/data/version.json"] = { HttpResponse(429, ByteArray(0), mapOf("retry-after" to "7200")) }
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { server.count("/data/version.json") == 2 })
        now += HOUR + 60_000L
        c.getSync("aengkol-01-01")
        Thread.sleep(150)
        assertEquals("429 waits for Retry-After (2 h), not 1 h", 2, server.count("/data/version.json"))
        now += HOUR
        server.overrides.remove("/data/version.json")
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { server.count("/data/version.json") == 3 })
        c.close()
    }

    @Test
    fun firstInstallFailureRetriesOnTheNextUseAfterTheNextTryTime() {
        val server = FixtureServer(offline = true)
        var now = NOW
        val c = client(server, now = { now })
        for (call in listOf<() -> Unit>({ c.getSync("aengkol-01-01") }, { c.searchSync("love") }, { c.collectionsSync() })) {
            try {
                call()
                fail("first run offline must report NETWORK")
            } catch (e: KwayriException) {
                assertEquals(KwayriErrorCode.NETWORK, e.code)
            }
        }
        // Never throws for these.
        assertEquals(emptyList<Variant>(), c.variantsSync("bongkkori-01-02"))
        assertNull(c.resolveVariantSync("bongkkori-01-02"))
        assertEquals(emptyList<Asset>(), c.recentStickersSync())
        assertEquals("one try; the next uses wait for the next-try time", 1, server.count("/data/version.json"))
        c.onAppForeground()
        Thread.sleep(150)
        assertEquals(1, server.count("/data/version.json"))
        server.offline = false
        now += 11_000L
        assertNotNull("recovers on the first use after 10 s", c.getSync("aengkol-01-01"))
        assertEquals(2, server.count("/data/version.json"))
        c.close()

        // 429 on a first install waits Retry-After — even user refresh() honors Retry-After (S3).
        val s429 = FixtureServer()
        s429.overrides["/data/version.json"] = { HttpResponse(429, ByteArray(0), mapOf("retry-after" to "120")) }
        var t = NOW
        val c2 = client(s429, now = { t })
        try {
            c2.collectionsSync()
            fail("NETWORK")
        } catch (_: KwayriException) {
        }
        t += 60_000L
        try {
            c2.collectionsSync()
        } catch (_: KwayriException) {
        }
        assertEquals(1, s429.count("/data/version.json"))
        assertFalse("refresh() honors active 429 Retry-After", c2.refreshSync())
        assertEquals(1, s429.count("/data/version.json"))
        s429.overrides.remove("/data/version.json")
        t += 61_000L
        assertTrue(c2.refreshSync())
        assertEquals(2, s429.count("/data/version.json"))
        assertEquals(3, c2.collectionsSync().size)
        c2.close()
    }

    @Test
    fun clockTurnedBackCountsAsStale() {
        val server = FixtureServer()
        var now = NOW
        val c = client(server, now = { now })
        c.getSync("aengkol-01-01")
        server.clear()
        now -= 3 * DAY
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { server.count("/data/version.json") == 1 })
        Thread.sleep(100)
        // Re-based to "now": one more hour later is fresh.
        now += HOUR
        c.getSync("aengkol-01-01")
        Thread.sleep(150)
        assertEquals(1, server.count("/data/version.json"))
        c.close()
    }

    @Test
    fun swapIsAllOrNothingAndRootIsStoredLast() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val c = client(server, storage)
        val oldTitle = c.getSync("aengkol-01-01")!!.title
        val oldRoot = JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_ROOT]!!)
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText.replace("Brand new title", "Tampered title")) // bytes ≠ name hash
        assertFalse(c.refreshSync())
        assertEquals("old data keeps answering", oldTitle, c.getSync("aengkol-01-01")!!.title)
        val lastId = server.json("b.").getJSONArray("stickers").let { it.getJSONObject(it.length() - 1).getString("id") }
        assertNotNull("the old base still has the sticker the new one drops", c.getSync(lastId))
        val rootAfterFail = JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_ROOT]!!)
        assertEquals("new root not stored", oldRoot.getJSONObject("data").getString("base"), rootAfterFail.getJSONObject("data").getString("base"))
        assertEquals(oldRoot.getString("etag"), rootAfterFail.getString("etag"))
        assertFalse("new base not stored either", JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_BASE]!!).getString("h") == next.root.getString("base"))

        // Fixed: the old ETag gets a 200 again and everything swaps.
        server.serve(next.langPath, next.langText)
        var notified = 0
        c.subscribe { change -> if (change == KwayriChange.UPDATE) notified++ }
        assertTrue(c.refreshSync())
        assertEquals("Brand new title", c.getSync("aengkol-01-01")!!.title)
        assertEquals(next.root.getString("base"), JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_ROOT]!!).getJSONObject("data").getString("base"))
        assertEquals(next.root.getString("base"), JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_BASE]!!).getString("h"))
        assertTrue(notified >= 1)
        // A pack detail held by the device is refreshed in the same swap only when its hash changed (it did not here).
        assertNull(c.getSync(lastId)) // dropped from the new base
        c.close()
    }

    @Test
    fun brokenFilesAreDroppedAndTheLastGoodCopyStays() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val c = client(server, storage)
        assertNotNull(c.getSync("aengkol-01-01"))
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.langPath, next.langText)
        for (broken in listOf("{not json", "[]", "{\"v\":3,\"packs\":[],\"stickers\":[]}", "")) {
            // Broken JSON / wrong shape: with the right name hash the shape check rejects it, otherwise the hash does.
            val h = KwayriClient.sha16(broken.toByteArray(Charsets.UTF_8))
            next.root.put("base", h)
            server.serveRoot(next.root)
            server.serve("/data/b.$h.json", broken)
            assertFalse(c.refreshSync())
            assertNotNull(c.getSync("aengkol-01-01"))
            assertEquals(3, c.collectionsSync().size)
        }
        // Root itself broken or of the wrong shape.
        for (bad in listOf("<html>", "{\"v\":2}", "null", "{\"v\":2,\"base\":\"../../x\",\"langs\":{}}")) {
            server.serve("/data/version.json", bad)
            assertFalse(c.refreshSync())
            assertNotNull(c.getSync("aengkol-01-01"))
        }
        c.close()
    }

    @Test
    fun languageFileFailuresFollowTheChain() {
        val server = FixtureServer()
        val jaPath = "/data/l/ja.${server.root().getJSONObject("langs").getString("ja")}.json"
        server.serve(jaPath, "gone", 404)
        val c = client(server, lang = "ja")
        // First install: ja is listed but missing → the next chain language (en) is used.
        val first = c.getSync("aengkol-01-01")!!
        assertEquals("en", first.lang)
        assertEquals(1, server.count("/data/l/en."))
        c.close()

        // With a base already on the device (root in hand), a missing language file falls back along the chain.
        val server2 = FixtureServer()
        val storage = MemoryStorage()
        val en = client(server2, storage, lang = "en")
        en.getSync("aengkol-01-01")
        en.close()
        val ja = client(server2, storage, lang = "ja")
        server2.serve(jaPath, "gone", 404)
        val asset = ja.getSync("aengkol-01-01")!!
        val enTitle = server2.json("l/en.").getJSONObject("stickers").getJSONArray("aengkol-01-01").getString(0)
        assertEquals("ja 404 → the held en file", enTitle, asset.title)
        assertEquals("en", asset.lang)
        assertTrue(ja.searchSync("love").isNotEmpty())
        ja.close()

        // Nothing at all in any language: title = id, no search results, drawing still works.
        val server3 = FixtureServer()
        for (f in File(fixtures(), "data/l").listFiles()!!) server3.serve("/data/l/${f.name}", "x", 500)
        val st3 = MemoryStorage()
        val warm = client(FixtureServer(), st3, lang = "en")
        warm.getSync("aengkol-01-01")
        warm.close()
        st3.map.keys.filter { it.startsWith("$ORIGIN|" + KwayriClient.KEY_LANG_PREFIX) }.forEach { st3.map.remove(it) }
        val bare = client(server3, st3, lang = "en")
        val a = bare.getSync("aengkol-01-01")!!
        val label = server3.json("p/aengkol-01.").getJSONArray("stickers").getJSONObject(0).getJSONObject("label")
        assertEquals("no language file: the pack detail's label (chain en → ko)", label.getString("en"), a.title)
        assertEquals("en", a.lang)
        assertEquals(emptyList<String>(), a.keywords)
        assertTrue(a.files.isNotEmpty())
        assertEquals(emptyList<Asset>(), bare.searchSync("love"))
        assertEquals(emptyList<EmotionChip>(), bare.emotionsSync())
        assertEquals("aengkol-01", bare.collectionsSync()[1].name)
        bare.close()
    }

    @Test
    fun serverErrorsAndOfflineKeepCachedAnswers() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        var now = NOW
        val c = client(server, storage, now = { now })
        c.getSync("bongkkori-01-02")
        c.variantsSync("bongkkori-01-02")
        c.close()
        // Restart offline: everything already seen answers from storage.
        val offline = FixtureServer(offline = true)
        now += 3 * DAY
        val o = client(offline, storage, now = { now })
        // 기본은 정지 그림, include면 저장된 변형 파일에서 공식 움직임을 붙인다(오프라인에서도).
        assertTrue(o.getSync("bongkkori-01-02")!!.files.none { it.preset == "motion" })
        val a = o.getSync("bongkkori-01-02", motion = KwayriMotion.INCLUDE)!!
        assertTrue(a.files.any { it.preset == "motion" })
        assertTrue(o.searchSync("love").isNotEmpty())
        assertEquals(3, o.collectionsSync().size)
        assertEquals("v_alice_wave", o.resolveVariantSync("bongkkori-01-02"))
        // A pack never opened: thumbnails from the base (B) instead of nothing.
        val b = o.getSync("jureunat-01-01")!!
        assertEquals(listOf("thumb"), b.files.map { it.preset })
        assertEquals(24, o.collectionSync("jureunat-01")!!.stickers.size)
        o.close()
        // 500 everywhere: same.
        val s500 = FixtureServer()
        for (p in listOf("/data/version.json")) s500.serve(p, "err", 500)
        val e = client(s500, storage, now = { now })
        assertNotNull(e.getSync("bongkkori-01-02"))
        e.close()
    }

    @Test
    fun timeLimitCoversAStalledBody() {
        val seenHeaders = Collections.synchronizedList(ArrayList<String>())
        val requestLines = Collections.synchronizedList(ArrayList<String>())
        val rootText = File(fixtures(), "data/version.json").readText(Charsets.UTF_8)
        val socket = ServerSocket(0)
        var stallRoot = true
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val s = try {
                    socket.accept()
                } catch (_: Throwable) {
                    break
                }
                thread(isDaemon = true) { trickle(s, seenHeaders, { stallRoot }, rootText, requestLines) }
            }
        }
        val origin = "http://127.0.0.1:${socket.localPort}"
        val c = KwayriClient(
            null,
            KwayriConfig(lang = "en", origin = origin, cacheEnabled = false, readTimeoutMs = 1000, connectTimeoutMs = 1000),
            HttpUrlConnectionTransport(1000, 1000),
            { NOW },
            {},
            { listOf("en") },
            0.0
        )
        val t0 = System.currentTimeMillis()
        try {
            c.getSync("aengkol-01-01")
            fail("stalled root must end in NETWORK")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.NETWORK, e.code)
        }
        val took = System.currentTimeMillis() - t0
        assertTrue("root stalled mid-body is cut at its limit (took $took ms)", took < 4000)
        // Root fine, base body stalls halfway: also cut.
        stallRoot = false
        val t1 = System.currentTimeMillis()
        try {
            c.getSync("aengkol-01-01")
            fail("stalled base must end in NETWORK")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.NETWORK, e.code)
        }
        val took2 = System.currentTimeMillis() - t1
        assertTrue("base stalled mid-body is cut at its limit (took $took2 ms, requests $requestLines)", took2 < 4000)
        assertTrue(seenHeaders.none { it.contains("identity", ignoreCase = true) })
        c.close()
        socket.close()
    }

    /** Sends headers announcing a long body, then one byte every 150 ms (each read is quick; only a total limit stops it). */
    private fun trickle(s: Socket, seen: MutableList<String>, stallRoot: () -> Boolean, rootText: String, lines: MutableList<String>) {
        try {
            s.use { sock ->
                val reader = sock.getInputStream().bufferedReader()
                val first = reader.readLine() ?: return
                lines.add("${System.currentTimeMillis() % 100000} $first")
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    seen.add(line)
                }
                val out = sock.getOutputStream()
                val isRoot = first.contains("/data/version.json")
                if (isRoot && !stallRoot()) {
                    val body = rootText.toByteArray(Charsets.UTF_8)
                    out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    out.write(body)
                    out.flush()
                    return
                }
                out.write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 100000\r\nConnection: close\r\n\r\n{".toByteArray())
                out.flush()
                repeat(60) {
                    Thread.sleep(150)
                    out.write(' '.code)
                    out.flush()
                }
            }
        } catch (_: Throwable) {
        }
    }

    @Test
    fun languageChangeInTheSessionSwapsOnlyTheLanguageFile() {
        val server = FixtureServer()
        var tags = listOf("en-US")
        val c = client(server, lang = null, tags = { tags })
        assertEquals("en", c.lang)
        val enTitle = c.getSync("aengkol-01-01")!!.title
        server.clear()
        var notified = 0
        c.subscribe { change -> if (change == KwayriChange.UPDATE) notified++ }
        tags = listOf("ko-KR", "en-US")
        c.onAppForeground()
        assertTrue(waitUntil { c.lang == "ko" && server.count("/data/l/ko.") == 1 })
        assertTrue(waitUntil { notified >= 1 })
        assertEquals("only the ko language file", listOf("/data/l/ko."), server.paths().map { it.substringBeforeLast('.').substringBeforeLast('.') + "." })
        val ko = c.getSync("aengkol-01-01")!!
        assertEquals("ko", ko.lang)
        assertTrue(ko.title != enTitle)
        assertTrue(c.searchSync("사랑").isNotEmpty())
        // In place, without a new client: setLang. Back to the device language with null.
        server.clear()
        c.setLang("ja")
        assertTrue(waitUntil { c.lang == "ja" && server.count("/data/l/ja.") == 1 })
        assertEquals(listOf("/data/l/ja."), server.paths().map { it.substringBeforeLast('.').substringBeforeLast('.') + "." })
        c.setLang(null)
        assertTrue(waitUntil { c.lang == "ko" && server.count("/data/l/ko.") == 1 })
        assertEquals("the old language file left the device when ja came in", 1, server.count("/data/l/ko."))
        c.close()
    }

    @Test
    fun oldKw1CacheIsIgnoredAndRemoved() {
        val dir = Files.createTempDirectory("kwayri-kw1-").toFile()
        val kv = File(dir, "kv").apply { mkdirs() }
        val legacy = FileKwayriStorage(kv)
        legacy.set("kw1:version", "{\"checkedAt\":${NOW},\"version\":{\"v\":1,\"catalog\":\"x\"}}")
        legacy.set("kw1:pack:aengkol-01", "{\"h\":\"x\",\"at\":1,\"data\":{\"slug\":\"aengkol-01\",\"stickers\":[]}}")
        legacy.set("kw1:recent:sticker", "[\"aengkol-01-01\"]")
        assertEquals(3, kv.listFiles()!!.size)
        val server = FixtureServer()
        val c = client(server, storage = null, cacheDir = dir)
        val a = c.getSync("aengkol-01-01")!!
        assertTrue("fresh v2 data, not the kw1 pack", a.files.isNotEmpty())
        assertEquals(1, server.count("/data/version.json"))
        assertTrue(kv.listFiles()!!.none { it.name.startsWith("kw1_") })
        assertTrue(kv.listFiles()!!.any { it.name.contains("kw2_root") })
        assertEquals(emptyList<String>(), c.recentIds())
        c.close()
    }

    @Test
    fun storageWriteFailuresKeepWorkingInMemory() {
        val throwing = object : KwayriStorage {
            override fun get(key: String): String? = null
            override fun set(key: String, value: String) = throw java.io.IOException("disk full")
            override fun delete(key: String) = throw SecurityException("nope")
        }
        val server = FixtureServer()
        val c = client(server, throwing)
        assertNotNull(c.getSync("bongkkori-01-02"))
        assertTrue(c.searchSync("love").isNotEmpty())
        c.recordRecent("bongkkori-01-02")
        assertEquals(listOf("bongkkori-01-02"), c.recentIds())
        assertEquals("v_alice_wave", c.resolveVariantSync("bongkkori-01-02"))
        val before = server.paths().size
        c.getSync("bongkkori-01-03")
        assertEquals("memory still serves", before, server.paths().size)
        c.close()

        // A failed rename never overwrites the stored value in place.
        val dir = Files.createTempDirectory("kwayri-rename-").toFile()
        val fs = FileKwayriStorage(dir)
        fs.set("kw2:base", "old")
        fs.rename = { _, _ -> false }
        try {
            fs.set("kw2:base", "new")
            fail("a failed replace is reported to the caller")
        } catch (_: java.io.IOException) {
        }
        assertEquals("old", fs.get("kw2:base"))
        assertTrue("no temp file left", dir.listFiles()!!.none { it.name.endsWith(".tmp") })
        fs.rename = ::renameReplacing
        fs.set("kw2:base", "new")
        assertEquals("new", fs.get("kw2:base"))

        // The client on a rename-failing disk: works, and the next start still finds the old good copy.
        val dir2 = Files.createTempDirectory("kwayri-rename2-").toFile()
        val ok = client(FixtureServer(), storage = null, cacheDir = dir2)
        ok.getSync("aengkol-01-01")
        ok.close()
        val next = FixtureServer()
        val cat = next.nextCatalog()
        next.serveRoot(cat.root)
        next.serve(cat.basePath, cat.baseText)
        next.serve(cat.langPath, cat.langText)
        val broken = KwayriClient(dir2, KwayriConfig(lang = "en", origin = ORIGIN), next.transport, { NOW + 2 * DAY }, {}, { listOf("en") }, 0.0)
        assertNotNull(broken.getSync("aengkol-01-01")) // background check swaps in memory
        assertTrue(waitUntil { broken.getSync("aengkol-01-01")?.title == "Brand new title" })
        broken.close()
    }

    @Test
    fun unsupportedVersionWarnsOnceAndLaterChecksContinue() {
        val server = FixtureServer()
        val logs = Collections.synchronizedList(ArrayList<String>())
        var now = NOW
        val c = client(server, now = { now }, logs = logs)
        val title = c.getSync("aengkol-01-01")!!.title
        val v3 = server.root().put("v", 3)
        server.serveRoot(v3)
        assertFalse(c.refreshSync())
        assertFalse(c.refreshSync())
        assertEquals(1, logs.count { it.contains("data/version.json v=3 is not delivery format 2") })
        assertEquals(title, c.getSync("aengkol-01-01")!!.title)
        // Rolled back to a (new) v2 root: picked up by the next check — no permanent stop.
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText)
        now += 2 * DAY
        c.getSync("aengkol-01-01")
        assertTrue(waitUntil { c.getSync("aengkol-01-01")?.title == "Brand new title" })
        c.close()
    }

    @Test
    fun closeRemovesTheLifecycleCallbackAndLaterCallsStillAnswer() {
        val app = FakeApp(Files.createTempDirectory("kwayri-app-").toFile())
        val real = KwayriClient(app, KwayriConfig(lang = "en", origin = "http://127.0.0.1:9", cacheEnabled = false))
        assertEquals(1, app.registered.size)
        real.close()
        assertEquals(listOf(app.registered[0]), app.unregistered)
        real.close() // twice is fine

        val server = FixtureServer()
        val c = client(server)
        c.getSync("aengkol-01-01")
        c.close()
        val latch = java.util.concurrent.CountDownLatch(1)
        var got: Asset? = null
        c.executeAsync({ c.getSync("aengkol-01-01") }) {
            got = it.getOrNull()
            latch.countDown()
        }
        assertTrue(latch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertNotNull(got)
        c.onAppForeground()
        c.triggerBackgroundRefresh()
    }

    private class FakeApp(private val cache: File) : Application() {
        val registered = ArrayList<ActivityLifecycleCallbacks>()
        val unregistered = ArrayList<ActivityLifecycleCallbacks>()
        override fun getApplicationContext(): Context = this
        override fun getCacheDir(): File = cache
        override fun registerActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            registered.add(callback)
        }

        override fun unregisterActivityLifecycleCallbacks(callback: ActivityLifecycleCallbacks) {
            unregistered.add(callback)
        }

        @Suppress("unused")
        fun start(a: Activity) = registered.forEach { it.onActivityStarted(a) }
    }

    @Test
    fun image429PausesImageRequestsForRetryAfter() {
        val server = FixtureServer()
        var now = NOW
        val c = client(server, now = { now })
        val url = c.getSync("aengkol-01-01")!!.files[0].url
        server.overrides[url.removePrefix(ORIGIN)] = { HttpResponse(429, ByteArray(0), mapOf("retry-after" to "30")) }
        assertNull(c.loadMediaSync(url))
        val other = c.getSync("aengkol-01-02")!!.files[0].url
        val before = server.count("/media/")
        assertNull("paused: an empty slot, no request", c.loadMediaSync(other))
        assertEquals(before, server.count("/media/"))
        now += 31_000L
        server.overrides.remove(url.removePrefix(ORIGIN))
        try {
            c.loadMediaSync(other)
        } catch (_: KwayriException) {
        }
        assertEquals("after Retry-After images are requested again", before + 1, server.count("/media/"))
        c.close()
    }

    @Test
    fun withdrawnListIsAppliedEverywhere() {
        val server = FixtureServer()
        val c = client(server)
        c.getSync("aengkol-01-01")
        c.recordRecent("aengkol-01-01")
        c.recordRecent("aengkol-01-02")
        assertTrue(waitUntil { c.recentIds().size == 2 })
        val body = JSONObject().put("v", 1).put("stickers", JSONArray().put("aengkol-01-01")).put("packs", JSONArray().put("jureunat-01")).put("variants", JSONArray().put("v_alice_wave")).toString()
        val root = server.root().put("withdrawn", KwayriClient.sha16(body.toByteArray(Charsets.UTF_8)))
        server.serveRoot(root)
        // Bytes that do not hash to the root's value are refused: nothing is withdrawn yet.
        server.serve("/data/withdrawn.json", body.replace("aengkol-01-01", "aengkol-01-09"))
        assertFalse(c.refreshSync())
        assertNotNull(c.getSync("aengkol-01-01"))
        server.serve("/data/withdrawn.json", body)
        assertTrue(c.refreshSync())
        try {
            c.getSync("aengkol-01-01")
            fail("WITHDRAWN")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.WITHDRAWN, e.code)
        }
        assertTrue(c.searchSync("peacock", SearchOptions(limit = 100)).none { it.id == "aengkol-01-01" })
        assertTrue(c.collectionsSync().none { it.id == "jureunat-01" })
        assertTrue(c.searchSync("love", SearchOptions(limit = 100)).none { it.id.startsWith("jureunat-01") })
        assertEquals(listOf("aengkol-01-02"), c.recentIds())
        assertEquals("v_bob_hop", c.resolveVariantSync("bongkkori-01-02"))
        c.close()
    }

    @Test
    fun unknownIdTriggersOneRecheckAtMostEveryTenMinutes() {
        val server = FixtureServer()
        var now = NOW
        val c = client(server, now = { now })
        c.getSync("aengkol-01-01")
        server.clear()
        now += 11 * 60 * 1000L
        assertNull(c.getSync("newpack-01-01"))
        assertEquals(1, server.count("/data/version.json"))
        assertNull(c.getSync("newpack-01-02"))
        assertEquals(1, server.count("/data/version.json"))
        c.close()
    }

    @Test
    fun rootFilesOriginMovesDataAndImages() {
        val server = FixtureServer()
        val cdn = "https://cdn.test"
        val cdnServer = FixtureServer()
        val root = server.root().put("files", "$cdn/")
        server.serveRoot(root)
        val both = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse =
                if (url.startsWith(cdn)) cdnServer.transport.get(url.replace(cdn, ORIGIN), headers) else server.transport.get(url, headers)
        }
        val c = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, storage = MemoryStorage()), both, { NOW }, {}, { listOf("en") }, 0.0)
        val a = c.getSync("bongkkori-01-02")!!
        assertTrue(a.files.all { it.url.startsWith("$cdn/media/") })
        assertEquals("only the root from the client origin", listOf("/data/version.json"), server.paths())
        assertTrue(cdnServer.paths().any { it.startsWith("/data/b.") } && cdnServer.paths().any { it.startsWith("/data/p/") })
        assertTrue(c.collectionsSync().all { it.cover!!.startsWith("$cdn/media/") })
        assertTrue(c.variantsSync("bongkkori-01-02")[0].files.motion!!.url.startsWith("$cdn/media/variants/"))
        c.close()
        // Not https → ignored.
        val plain = FixtureServer()
        plain.serveRoot(plain.root().put("files", "http://evil.test"))
        val p = client(plain)
        assertTrue(p.getSync("bongkkori-01-02")!!.files.all { it.url.startsWith("$ORIGIN/media/") })
        p.close()
    }

    @Test
    fun languageFilesTheRootDropsAreDeleted() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val c = client(server, storage, lang = "en")
        c.getSync("aengkol-01-01")
        c.setLang("ja")
        assertTrue(waitUntil { storage.map.containsKey("$ORIGIN|" + KwayriClient.KEY_LANG_PREFIX + "ja") })
        c.setLang("en")
        assertTrue(waitUntil { c.lang == "en" })
        val root = server.root()
        root.getJSONObject("langs").remove("ja")
        server.serveRoot(root)
        c.refreshSync()
        assertFalse(storage.map.containsKey("$ORIGIN|" + KwayriClient.KEY_LANG_PREFIX + "ja"))
        assertTrue(storage.map.containsKey("$ORIGIN|" + KwayriClient.KEY_LANG_PREFIX + "en"))
        c.close()
    }

    @Test
    fun drawOnlyDeviceNeverDownloadsALanguageFile() {
        val server = FixtureServer()
        val c = client(server, lang = "ja")
        val drawn = c.getSync("aengkol-01-01", includeKeywords = false)!!
        val label = server.json("p/aengkol-01.").getJSONArray("stickers").getJSONObject(0).getJSONObject("label")
        assertEquals(label.optString("ja", label.optString("en")), drawn.title)
        assertEquals(if (label.has("ja")) "ja" else "en", drawn.lang)
        assertEquals(emptyList<String>(), drawn.keywords)
        assertEquals("aengkol-01", drawn.collection.name)
        assertTrue(drawn.files.isNotEmpty())
        assertEquals(server.paths().toString(), 0, server.count("/data/l/"))
        assertEquals(4, server.paths().size) // root, base, withdrawn, pack detail
        // A new catalog: still no language file for this device.
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText)
        assertTrue(c.refreshSync())
        assertEquals(0, server.count("/data/l/"))
        assertNotNull(c.getSync("aengkol-01-02", includeKeywords = false))
        assertEquals(0, server.count("/data/l/"))
        c.close()
    }

    @Test
    fun heldLanguageThatFailsKeepsTheOldSet() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val c = client(server, storage, lang = "en")
        val oldTitle = c.getSync("aengkol-01-01")!!.title
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, "gone", 404) // en changed but missing; ko is fine — still no switch to ko
        assertFalse(c.refreshSync())
        val a = c.getSync("aengkol-01-01")!!
        assertEquals(oldTitle, a.title)
        assertEquals("en", a.lang)
        assertEquals(0, server.count("/data/l/ko."))
        c.close()
    }

    @Test
    fun notModifiedNeverGivesADrawOnlyDeviceALanguageFile() {
        val server = FixtureServer()
        var now = NOW
        val c = client(server, now = { now })
        c.getSync("aengkol-01-01", includeKeywords = false)
        now += 2 * DAY
        c.getSync("aengkol-01-01", includeKeywords = false)
        assertTrue(waitUntil { server.count("/data/version.json") == 2 })
        Thread.sleep(150)
        val second = server.requests.last { it.first.endsWith("/data/version.json") }
        assertTrue(second.second.containsKey("If-None-Match"))
        assertEquals(server.paths().toString(), 0, server.count("/data/l/"))
        c.close()
    }

    @Test
    fun storedWithdrawnListThatDoesNotMatchTheRootIsFetchedAgain() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val c = client(server, storage)
        c.getSync("aengkol-01-01")
        c.close()
        // A later write of the withdrawn list failed: the stored copy is an older one.
        storage.map["$ORIGIN|" + KwayriClient.KEY_WITHDRAWN] = "{\"h\":\"0000000000000000\",\"at\":1,\"data\":{\"v\":1,\"stickers\":[],\"packs\":[],\"variants\":[]}}"
        server.clear()
        val again = client(server, storage)
        assertNotNull(again.getSync("aengkol-01-01"))
        assertTrue(waitUntil { server.count("/data/withdrawn.json?v=") == 1 })
        assertEquals(0, server.count("/data/version.json"))
        assertEquals(server.root().getString("withdrawn"), JSONObject(storage.map["$ORIGIN|" + KwayriClient.KEY_WITHDRAWN]!!).getString("h"))
        again.close()
    }

    @Test
    fun offlineLanguageChangeKeepsAnyHeldLanguageFile() {
        val storage = MemoryStorage()
        val warm = client(FixtureServer(), storage, lang = "de")
        assertTrue(warm.searchSync("liebe").isNotEmpty())
        warm.close()
        // Restart offline with the device now in Japanese: no ja file, nothing of [ja, en, ko] held — keep de.
        val offline = FixtureServer(offline = true)
        val c = client(offline, storage, lang = null, tags = { listOf("ja-JP") })
        assertEquals("ja", c.lang)
        assertTrue("chips stay", c.emotionsSync().isNotEmpty())
        assertTrue("search stays", c.searchSync("liebe").isNotEmpty())
        assertEquals("de", c.getSync("aengkol-01-01")!!.lang)
        c.close()
    }

    @Test
    fun hugeLimitDoesNotOverflow() {
        val c = client(FixtureServer())
        val all = c.searchSync("love", SearchOptions(limit = 1000)).map { it.id }
        assertEquals(all.drop(1), c.searchSync("love", SearchOptions(offset = 1, limit = Int.MAX_VALUE)).map { it.id })
        assertEquals(emptyList<Asset>(), c.searchSync("love", SearchOptions(offset = Int.MAX_VALUE, limit = Int.MAX_VALUE)))
        c.close()
    }

    @Test
    fun drawOnlyDeviceLanguageChangeFetchesNothing() {
        val server = FixtureServer()
        var tags = listOf("en-US")
        val c = client(server, lang = null, tags = { tags })
        c.getSync("aengkol-01-01", includeKeywords = false)
        server.clear()
        var notified = 0
        c.subscribe { change -> if (change == KwayriChange.UPDATE) notified++ }
        tags = listOf("ja-JP")
        c.onAppForeground()
        assertTrue(waitUntil { c.lang == "ja" && notified >= 1 })
        Thread.sleep(100)
        assertEquals(emptyList<String>(), server.paths())
        val label = server.json("p/aengkol-01.").getJSONArray("stickers").getJSONObject(0).getJSONObject("label")
        if (label.has("ja")) assertEquals(label.getString("ja"), c.getSync("aengkol-01-01", includeKeywords = false)!!.title)
        c.close()
    }

    @Test
    fun brokenPreferredLanguageIsNotRetriedEveryMinute() {
        val server = FixtureServer()
        var now = NOW
        val storage = MemoryStorage()
        // A device holding en (search used) whose device language is ja, but ja is missing on the server.
        val warm = client(server, storage, lang = "en", now = { now })
        warm.searchSync("love")
        warm.close()
        val jaPath = "/data/l/ja.${server.root().getJSONObject("langs").getString("ja")}.json"
        server.serve(jaPath, "gone", 404)
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText)
        val c = client(server, storage, lang = null, tags = { listOf("ja-JP") }, now = { now })
        assertTrue(c.refreshSync())
        assertEquals("the language actually in use", "en", c.lang)
        val tries = server.count("/data/l/ja.")
        repeat(3) {
            now += 61_000L
            c.searchSync("love")
        }
        assertEquals("no ja retry loop", tries, server.count("/data/l/ja."))
        c.close()
    }

    @Test
    fun prefetchDrawsAndWarmsOneThumbnail() {
        val server = FixtureServer()
        val c = client(server)
        c.prefetchSync(listOf("bongkkori-01-02", "bongkkori-01-03"))
        assertEquals(0, server.count("/data/l/"))
        val media = server.paths().filter { it.startsWith("/media/") }
        assertEquals(media.toString(), 2, media.size)
        assertTrue(media.all { it.contains(".s.") })
        c.close()
    }

    @Test
    fun withdrawnPackDroppedFromTheBaseStillHasItsPicturesRemoved() {
        val dir = Files.createTempDirectory("kwayri-wd-").toFile()
        val server = FixtureServer()
        val c = KwayriClient(dir, KwayriConfig(lang = "en", origin = ORIGIN), server.transport, { NOW }, {}, { listOf("en") }, 0.0)
        val a = c.getSync("bongkkori-01-24")!!
        val url = a.files.first { it.preset == "original" }.url
        c.diskMedia!!.put(url, byteArrayOf(1, 2, 3))
        assertTrue(c.diskMedia.contains(url))
        // Next catalog drops bongkkori-01 from the base AND withdraws it.
        val base = server.json("b.")
        val packs = base.getJSONArray("packs")
        for (i in packs.length() - 1 downTo 0) if (packs.getJSONObject(i).getString("slug") == "bongkkori-01") packs.remove(i)
        val rows = base.getJSONArray("stickers")
        for (i in rows.length() - 1 downTo 0) if (rows.getJSONObject(i).getString("id").startsWith("bongkkori-01")) rows.remove(i)
        val baseText = base.toString()
        val bh = KwayriClient.sha16(baseText.toByteArray(Charsets.UTF_8))
        val wd = JSONObject().put("v", 1).put("stickers", JSONArray()).put("packs", JSONArray().put("bongkkori-01")).put("variants", JSONArray()).toString()
        val root = server.root().put("base", bh).put("withdrawn", KwayriClient.sha16(wd.toByteArray(Charsets.UTF_8)))
        server.serveRoot(root)
        server.serve("/data/b.$bh.json", baseText)
        server.serve("/data/withdrawn.json", wd)
        assertTrue(c.refreshSync())
        assertFalse("pictures of the withdrawn pack are gone", c.diskMedia.contains(url))
        c.close()
    }

    @Test
    fun spriteSheetCarriesItsFrameTable() {
        val raw = JSONObject().put("id", "v_s").put("creatorId", "u").put("files", JSONObject()
            .put("motion", JSONObject().put("f", "AcWSpfZD"))
            .put("sheet", JSONObject().put("f", "AcWSpfZD").put("frames", 6).put("cols", 3).put("json", "media/variants/abc.json")))
        val v = KwayriVariants.toVariant(raw, "bongkkori-01-02", ORIGIN)
        assertEquals("$ORIGIN/media/variants/abc.json", v.files.sheet!!.json)
        assertEquals(6, v.files.sheet!!.frames)
        assertNull(v.files.motion!!.json)
    }

    @Test
    fun garbageEverywhereNeverThrowsAnythingElse() {
        val junk = listOf("", "{", "[]", "null", "{\"v\":2}", "\u0000\u0001", "{\"v\":2,\"packs\":{},\"stickers\":\"x\"}")
        val rnd = java.util.Random(7)
        val server = FixtureServer()
        val real = server.transport
        val chaos = object : HttpTransport {
            override fun get(url: String, headers: Map<String, String>): HttpResponse {
                return when (rnd.nextInt(5)) {
                    0 -> throw RuntimeException("boom")
                    1 -> HttpResponse(200, junk[rnd.nextInt(junk.size)].toByteArray())
                    2 -> HttpResponse(listOf(301, 404, 500, 503, 429)[rnd.nextInt(5)], ByteArray(0))
                    else -> real.get(url, headers)
                }
            }
        }
        repeat(30) { round ->
            val c = KwayriClient(null, KwayriConfig(lang = listOf("ko", "en", "ja", null)[round % 4], origin = ORIGIN, storage = MemoryStorage()), chaos, { NOW + round * DAY }, {}, { listOf("de-DE") }, 0.0)
            val calls = listOf<() -> Any?>(
                { c.getSync("bongkkori-01-02") }, { c.searchSync("love") }, { c.searchSync("", SearchOptions(emotion = "고마워")) },
                { c.collectionsSync() }, { c.collectionSync("aengkol-01") }, { c.emotionsSync() }, { c.variantsSync("bongkkori-01-02") },
                { c.resolveVariantSync("bongkkori-01-02", "random") }, { c.recentStickersSync() }, { c.refreshSync() }, { c.prefetchSync(listOf("aengkol-01-01")) }
            )
            repeat(3) {
                for (call in calls) {
                    try {
                        call()
                    } catch (e: KwayriException) {
                        assertEquals("only a first-run NETWORK may escape", KwayriErrorCode.NETWORK, e.code)
                    }
                }
            }
            c.close()
        }
    }

    @Test
    fun bindAssetMakesZeroCatalogOrPackDetailRequests() {
        val server = FixtureServer()
        val c = client(server)
        val searchHits = c.searchSync("love")
        assertTrue(searchHits.isNotEmpty())
        val baseOnlyAsset = searchHits.first()
        assertEquals(listOf("thumb"), baseOnlyAsset.files.map { it.preset })
        server.clear()

        val view = KwayriStickerView(FakeApp(Files.createTempDirectory("kwayri-bind-").toFile()))
        view.bindAsset(baseOnlyAsset, c, animate = false)
        // Wait for async thumbnail load on worker thread; zero /data/p/* or /data/* requests may occur.
        assertTrue(waitUntil { server.paths().any { it.startsWith("/media/") } })
        Thread.sleep(100)
        assertEquals("bindAsset must never request pack details", 0, server.count("/data/p/"))
        assertEquals("bindAsset must make zero /data/ requests", 0, server.count("/data/"))

        // Recording a recent sticker also never triggers a pack detail reload on bound or standalone views.
        c.recordRecent(baseOnlyAsset.id)
        Thread.sleep(100)
        assertEquals(0, server.count("/data/p/"))
        assertEquals(0, server.count("/data/"))
        c.close()
    }

    @Test
    fun subscriptionDistinguishesUpdateAndRecent() {
        val server = FixtureServer()
        val c = client(server)
        c.getSync("aengkol-01-01")
        val events = Collections.synchronizedList(ArrayList<KwayriChange>())
        c.subscribe { events.add(it) }

        c.recordRecent("aengkol-01-01")
        assertTrue(waitUntil { events.contains(KwayriChange.RECENT) })
        Thread.sleep(80)
        assertEquals("recordRecent must emit RECENT only", listOf(KwayriChange.RECENT), events.toList())

        events.clear()
        val next = server.nextCatalog()
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText)
        assertTrue(c.refreshSync())
        assertTrue("catalog swap emits UPDATE", KwayriChange.UPDATE in events)
        assertFalse("catalog swap does not emit RECENT", KwayriChange.RECENT in events)
        c.close()
    }

    @Test
    fun requiredChildWriteFailureKeepsOldRootEtagAndLanguageFiles() {
        val server = FixtureServer()
        val backing = MemoryStorage()
        var failKeyPrefix: String? = null
        val flaky = object : KwayriStorage {
            override fun get(key: String): String? = backing.get(key)
            override fun set(key: String, value: String) {
                val p = failKeyPrefix
                if (p != null && key.contains(p)) throw java.io.IOException("simulated disk full on $key")
                backing.set(key, value)
            }
            override fun delete(key: String) = backing.delete(key)
        }
        val c = client(server, flaky, lang = "en")
        val oldTitle = c.getSync("aengkol-01-01")!!.title
        val rootKey = "$ORIGIN|" + KwayriClient.KEY_ROOT
        val enKey = "$ORIGIN|" + KwayriClient.KEY_LANG_PREFIX + "en"
        val oldRootStored = JSONObject(backing.map[rootKey]!!)
        val oldEtag = oldRootStored.getString("etag")
        val oldBaseHash = oldRootStored.getJSONObject("data").getString("base")
        assertNotNull(backing.map[enKey])

        // Publish v2 and fail persistence of the required base file.
        val next = server.nextCatalog(title = "V2 title")
        server.serveRoot(next.root)
        server.serve(next.basePath, next.baseText)
        server.serve(next.langPath, next.langText)
        failKeyPrefix = KwayriClient.KEY_BASE

        assertTrue(c.refreshSync())
        // In-memory client continues working without crashing.
        assertEquals("V2 title", c.getSync("aengkol-01-01")!!.title)
        // Stored root & ETag MUST remain at v1 so a restart or later sync recovers cleanly.
        val storedAfterFail = JSONObject(backing.map[rootKey]!!)
        assertEquals("root must not advance on required child write failure", oldBaseHash, storedAfterFail.getJSONObject("data").getString("base"))
        assertEquals("etag must not advance on required child write failure", oldEtag, storedAfterFail.getString("etag"))
        assertNotNull("existing language file must not be deleted", backing.map[enKey])

        // Also verify switching language when new language write fails preserves the old language file and root.
        failKeyPrefix = KwayriClient.KEY_LANG_PREFIX + "ja"
        val next2 = server.nextCatalog(title = "V3 title")
        server.serveRoot(next2.root)
        server.serve(next2.basePath, next2.baseText)
        server.serve(next2.langPath, next2.langText)
        val switchedClient = client(server, flaky, lang = "ja")
        switchedClient.refreshSync()
        assertNotNull("old en language file preserved when ja write fails", backing.map[enKey])
        assertEquals(oldBaseHash, JSONObject(backing.map[rootKey]!!).getJSONObject("data").getString("base"))
        switchedClient.close()

        // Once disk recovers, next refresh persists base + lang + new root + new etag.
        failKeyPrefix = null
        c.refreshSync()
        assertEquals(next2.root.getString("base"), JSONObject(backing.map[rootKey]!!).getJSONObject("data").getString("base"))
        assertTrue(JSONObject(backing.map[rootKey]!!).getString("etag") != oldEtag)
        assertEquals("old title was replaced", true, oldTitle != "V3 title")
        c.close()
    }

    @Test
    fun retryClearsAutomaticCooldownAndFileBackoffImmediately() {
        val server = FixtureServer(offline = true)
        var now = NOW
        val c = client(server, now = { now })
        try {
            c.collectionsSync()
            fail("expected NETWORK")
        } catch (e: KwayriException) {
            assertEquals(KwayriErrorCode.NETWORK, e.code)
        }
        assertEquals(1, server.count("/data/version.json"))
        // Come back online 1 second later (still inside the 10-second automatic first-install wait).
        server.offline = false
        now += 1_000L
        try {
            c.collectionsSync()
            fail("automatic retry still in 10s cooldown")
        } catch (_: KwayriException) {
        }
        assertEquals(1, server.count("/data/version.json"))
        // User taps [Retry] → refreshSync() clears the automatic cooldown immediately.
        assertTrue(c.refreshSync())
        assertEquals(2, server.count("/data/version.json"))
        assertEquals(3, c.collectionsSync().size)

        // Now fail a specific pack detail (sets 60-second file backoff), then recover and press [Retry].
        val detailHash = server.json("b.").getJSONArray("packs").getJSONObject(0).getString("detail")
        val slug = server.json("b.").getJSONArray("packs").getJSONObject(0).getString("slug")
        val packPath = "/data/p/$slug.$detailHash.json"
        server.serve(packPath, "err", 500)
        val fallback = c.collectionSync(slug)!!
        assertEquals("fallback uses base thumbs only", listOf("thumb"), fallback.stickers.first().files.map { it.preset })
        server.overrides.remove(packPath)
        now += 5_000L // still inside 60s file backoff
        assertEquals("still in file backoff", listOf("thumb"), c.collectionSync(slug)!!.stickers.first().files.map { it.preset })
        // User taps [Retry] → clears file backoff even when root answers 304.
        c.refreshSync()
        val full = c.collectionSync(slug)!!
        assertTrue("full pack detail loaded immediately after retry", full.stickers.first().files.any { it.preset == "original" })
        c.close()
    }

    @Test
    fun forLangReusesDerivedClientWithKoreanChipsSearchAndPackNames() {
        val server = FixtureServer()
        val en = KwayriClient(
            cacheDir = null,
            config = KwayriConfig(lang = "en", origin = ORIGIN, key = "kw_pk_test", storage = MemoryStorage()),
            transport = server.transport,
            clock = { NOW },
            logger = {},
            deviceTags = { listOf("en-US") },
            jitter = 0.0
        )
        assertTrue(en.forLang(null) === en)
        assertTrue(en.forLang("en") === en)
        assertTrue(en.forLang("en-US") === en)

        val ko = en.forLang("ko")
        assertTrue(ko !== en)
        assertTrue("same derived client reused per language", en.forLang("ko") === ko)
        assertTrue("normalized tag reuses same derived client", en.forLang("ko-KR") === ko)
        assertEquals(en.origin, ko.origin)
        assertEquals(en.config.key, ko.config.key)
        assertEquals("ko", ko.lang)

        val chips = ko.emotionsSync()
        assertTrue(chips.isNotEmpty())
        assertEquals("고마워", chips.first().label)
        val loveHits = ko.searchSync("사랑해")
        assertTrue("Korean search returns results", loveHits.isNotEmpty())
        val koPacks = ko.collectionsSync()
        val enPacks = en.collectionsSync()
        assertEquals("en", en.lang)
        assertTrue("pack names reflect picker lang", koPacks.first().name != enPacks.first().name)
        en.close()
    }

    /** RTF3: 최근 목록을 바꾼 적 없는 클라이언트·이미 닫은 클라이언트는 같은 저장소의 다른 클라이언트가 쓴 최신 목록을 덮지 않는다. */
    @Test
    fun closingNeverOverwritesAnotherClientsRecentList() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        // 1. 중복 close: c1(a 기록·닫음) → c2(b 기록·닫음) → c1 다시 close해도 [b, a] 그대로
        val c1 = client(server, storage = storage, lang = "en")
        c1.recordRecent("aengkol-01-01")
        assertTrue(waitUntil { storedRecent(storage) == listOf("aengkol-01-01") })
        c1.close()
        val c2 = client(server, storage = storage, lang = "en")
        c2.recordRecent("bongkkori-01-02")
        assertTrue(waitUntil { storedRecent(storage) == listOf("bongkkori-01-02", "aengkol-01-01") })
        c2.close()
        c1.close()
        Thread.sleep(100)
        assertEquals(listOf("bongkkori-01-02", "aengkol-01-01"), storedRecent(storage))

        // 2. 기록한 적 없는 클라이언트(읽기만, 메모리 [])의 close는 다른 클라이언트가 쓴 목록을 []로 덮지 않는다
        val other = MemoryStorage()
        val idle = client(server, storage = other, lang = "en")
        assertTrue(idle.searchSync("love").isNotEmpty())
        assertEquals(emptyList<String>(), idle.recentIds())
        val writer = client(server, storage = other, lang = "en")
        writer.recordRecent("aengkol-01-01")
        assertTrue(waitUntil { storedRecent(other) == listOf("aengkol-01-01") })
        writer.close()
        idle.close()
        Thread.sleep(100)
        assertEquals(listOf("aengkol-01-01"), storedRecent(other))
    }

    /** RTF4: 기록 → 닫기 → 같은 저장소 새 클라이언트가 바로 읽어도 방금 기록한 것이 있다. 쓰기가 실패하면 다음 기회에 다시 쓴다. */
    @Test
    fun recordedRecentSurvivesImmediateRestartAndRetriesFailedWrites() {
        val server = FixtureServer()
        repeat(20) {
            val storage = MemoryStorage()
            val c1 = client(server, storage = storage, lang = "en")
            c1.recordRecent("aengkol-01-01")
            c1.close()
            val c2 = client(server, storage = storage, lang = "en")
            assertEquals(listOf("aengkol-01-01"), c2.recentIds())
            c2.close()
        }
        // 저장소 쓰기가 한 번 실패해도 같은 스티커를 다시 고르거나 닫을 때 다시 쓴다.
        val failing = object : KwayriStorage {
            val inner = MemoryStorage()
            @Volatile var broken = true
            override fun get(key: String) = inner.get(key)
            override fun set(key: String, value: String) {
                if (broken && key.endsWith(KwayriClient.KEY_RECENT)) throw java.io.IOException("disk full")
                inner.set(key, value)
            }
            override fun delete(key: String) = inner.delete(key)
        }
        val c = client(server, storage = failing, lang = "en")
        c.recordRecent("aengkol-01-01")
        Thread.sleep(100)
        assertNull(storedRecent(failing.inner))
        failing.broken = false
        c.close()
        assertEquals(listOf("aengkol-01-01"), storedRecent(failing.inner))
    }

    private fun storedRecent(storage: MemoryStorage): List<String>? =
        storage.map.entries.firstOrNull { it.key.endsWith(KwayriClient.KEY_RECENT) }?.value?.let { text -> JSONObject(text).optJSONArray("data")?.let { arr -> (0 until arr.length()).map { arr.getString(it) } } }

    /** R46 (red team round 2, C#3): a picker-language view records into the app client's one recent list and both hear it. */
    @Test
    fun forLangViewSharesRecentListAndImageCachesWithItsParent() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val en = client(server, storage = storage, lang = "en")
        val ko = en.forLang("ko")
        val picked = ko.searchSync("사랑해").first().id
        assertTrue(en.searchSync("love").isNotEmpty())
        val enHeard = Collections.synchronizedList(ArrayList<KwayriChange>())
        val koHeard = Collections.synchronizedList(ArrayList<KwayriChange>())
        en.subscribe { if (it == KwayriChange.RECENT) enHeard.add(it) }
        ko.subscribe { if (it == KwayriChange.RECENT) koHeard.add(it) }

        ko.recordRecent(picked)
        assertEquals("the app client sees the pick", listOf(picked), en.recentIds())
        assertEquals(listOf(picked), en.recentStickersSync().map { it.id })
        assertEquals(listOf(KwayriChange.RECENT), enHeard.toList())
        assertEquals(listOf(KwayriChange.RECENT), koHeard.toList())

        en.recordRecent("aengkol-01-01")
        assertEquals("the view sees the app client's pick", listOf("aengkol-01-01", picked), ko.recentIds())
        assertEquals(listOf(KwayriChange.RECENT, KwayriChange.RECENT), koHeard.toList())

        assertTrue("one image cache on disk", ko.diskMedia === en.diskMedia)
        en.close() // 바꾼 최근 목록은 close가 디스크에 맞춘다(기다리지 않아도 재시작에서 읽힌다)
        // One list on the device: a restarted app client reads both picks.
        val again = client(server, storage = storage, lang = "en")
        assertTrue(again.searchSync("love").isNotEmpty())
        assertEquals(listOf("aengkol-01-01", picked), again.recentIds())
        again.close()
    }
}
