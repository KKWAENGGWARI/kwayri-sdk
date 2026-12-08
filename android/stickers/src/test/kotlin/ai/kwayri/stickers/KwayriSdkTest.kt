package ai.kwayri.stickers

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Contract tables shared with JS/iOS: media codes, search order, Asset A/B, languages, variants. */
class KwayriSdkTest {

    @Test
    fun localeChainMatchesAssetContract() {
        assertEquals(listOf("pt-BR", "pt", "en", "ko"), LocaleChain.buildChain("pt-PT"))
        assertEquals(listOf("en", "ko"), LocaleChain.buildChain("ar"))
        assertEquals(listOf("ko", "en"), LocaleChain.buildChain("ko-KR"))
        assertEquals(listOf("zh-Hant", "zh", "en", "ko"), LocaleChain.buildChain("zh-TW"))
        assertEquals(listOf("zh-Hans", "zh", "en", "ko"), LocaleChain.buildChain("zh-CN"))
        assertEquals(listOf("id", "en", "ko"), LocaleChain.buildChain("in-ID"))
        assertEquals("ja", LocaleChain.pickLocale("ja-JP"))
        assertNull(LocaleChain.pickLocale("ar-AE"))
        // The root's `langs` decides: a language added later is used without a new SDK.
        val withArabic = listOf("ko", "en", "ar")
        assertEquals("ar", LocaleChain.pickLanguage(listOf("ar-AE", "en-US"), withArabic))
        assertEquals("en", LocaleChain.pickLanguage(listOf("ar-AE", "en-US")))
        assertEquals("en", LocaleChain.pickLanguage(listOf("xx")))
        assertNull(LocaleChain.matchLanguage("zh-TW", listOf("ko", "en")))
    }

    @Test
    fun rootAddressIsFrozenForTheFormat() {
        // DELIVERY.md §6: format 2 reads data/version.json forever; the shared table is what every SDK and the build check.
        val roots = JSONObject(File(fixtures(), "delivery-roots.json").readText(Charsets.UTF_8)).getJSONObject("roots")
        assertEquals(roots.getString(RootDoc.VERSION.toString()), RootDoc.PATH)
        assertEquals("data/version.json", roots.getString("2"))
    }

    @Test
    fun mediaCodesMatchSharedTable() {
        val table = JSONObject(File(fixtures(), "media-codes.json").readText(Charsets.UTF_8))
        val ok = table.getJSONArray("ok")
        assertTrue(ok.length() > 0)
        for (i in 0 until ok.length()) {
            val c = ok.getJSONObject(i)
            assertEquals("ok #$i ${c.getString("code")}", c.getString("path"), MediaCode.decodeMedia(c.getString("code"), c.getString("owner")))
        }
        val bad = table.getJSONArray("bad")
        assertTrue(bad.length() > 0)
        for (i in 0 until bad.length()) {
            val c = bad.getJSONObject(i)
            assertNull("bad #$i (${c.optString("why")})", MediaCode.decodeMedia(c.getString("code"), c.getString("owner")))
        }
        // Never throws, whatever comes in.
        for (junk in listOf(null, "", "!!!!!!!!", "A".repeat(65), "AAAAAAAA", "\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000", "media/x/../../etc")) {
            MediaCode.decodeMedia(junk, "aengkol-01-01")
            MediaCode.decodeMedia("bQShRsvB", junk)
        }
        assertEquals("https://o.test/media/aengkol-01/kwayri-aengkol-01-01.75bd58b0.webp", MediaCode.mediaUrl("bQShRsvB", "aengkol-01-01", "https://o.test/"))
        assertNull(MediaCode.mediaUrl("bQShRsvB", "aengkol-01-02", "https://o.test"))
    }

    @Test
    fun searchMatchesSharedCases() {
        val cases = JSONArray(File(fixtures(), "search-cases.json").readText(Charsets.UTF_8))
        assertTrue(cases.length() > 0)
        val clients = HashMap<String, KwayriClient>()
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val lang = c.getString("lang")
            val client = clients.getOrPut(lang) {
                KwayriClient(null, KwayriConfig(lang = lang, origin = ORIGIN, cacheEnabled = false), FixtureServer().transport, { NOW }, {})
            }
            val expected = ToAsset.jsonArrayToStrings(c.getJSONArray("ids"))
            val actual = client.searchSync(c.getString("q"), SearchOptions(limit = 1000)).map { it.id }
            assertEquals("search #$i lang=$lang q='${c.getString("q")}'", expected, actual)
        }
        clients.values.forEach { it.close() }
    }

    @Test
    fun emotionChipsComeFromTheLanguageFileAndFilterByQueryThenLabel() {
        val server = FixtureServer()
        val en = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, cacheEnabled = false), server.transport, { NOW }, {})
        val enFile = server.json("l/en.")
        val chips = en.emotionsSync()
        assertEquals(enFile.getJSONArray("chips").length(), chips.size)
        assertEquals("고마워", chips[0].id)
        assertEquals("thanks", chips[0].label)
        // The chip filter runs the chip's q (else label) through the same ranking.
        val lf = LangFile.parse(enFile, null, "en")!!
        val base = BaseFile.parse(server.json("b."), null)!!
        val chip = lf.chips.first { it.id == "배고파" }
        val expected = SearchEngine.rank(base.ids, chip.q ?: chip.label, { SearchEngine.wordsIn(lf.stickers[it]) }, lf.packs)
        assertTrue(expected.isNotEmpty())
        assertEquals(expected, en.searchSync("", SearchOptions(emotion = "배고파", limit = 1000)).map { it.id })
        // With a query: the intersection, in query order.
        val both = en.searchSync("hungry", SearchOptions(emotion = "배고파", limit = 1000)).map { it.id }
        val queryOnly = en.searchSync("hungry", SearchOptions(limit = 1000)).map { it.id }
        assertEquals(queryOnly.filter { it in expected }, both)
        assertEquals(emptyList<Asset>(), en.searchSync("", SearchOptions(emotion = "없는칩")))
        en.close()
    }

    @Test
    fun pickFileMatchesAssetContract() {
        val asset = Asset(
            id = "bongkkori-01-02",
            collection = CollectionRef("bongkkori-01", "Fox"),
            title = "Hug",
            keywords = listOf("hug"),
            usage = null,
            lang = "en",
            animated = true,
            files = listOf(
                AssetFile("webp", 360, 360, 8034, "https://stickers.kwayri.ai/media/orig.webp", "original"),
                AssetFile("webp", 180, 180, null, "https://stickers.kwayri.ai/media/thumb.webp", "thumb"),
                AssetFile("png", 512, 512, 100, "https://stickers.kwayri.ai/media/p512.png", "discord"),
                AssetFile("webp", 360, 360, 24920, "https://stickers.kwayri.ai/media/motion.webp", "motion")
            ),
            attribution = Attribution.DEFAULT,
            license = License("kwayri-stickers", "https://stickers.kwayri.ai/license"),
            credentials = Credentials(true, "2026-11-01T19:49:11.270Z"),
            links = AssetLinks("p", "e", "o")
        )
        assertEquals("motion", ToAsset.pickFile(asset, size = 64.0, scale = 2.0, animate = true)?.preset)
        assertEquals("thumb", ToAsset.pickFile(asset, size = 64.0, scale = 2.0, animate = false)?.preset)
        assertEquals("original", ToAsset.pickFile(asset, size = 64.0, scale = 3.0, animate = false)?.preset)
        assertEquals("thumb", ToAsset.pickFile(asset, size = 120.0, scale = 1.0, animate = false)?.preset)
        assertEquals("original", ToAsset.pickFile(asset, size = null, scale = 1.0, animate = false)?.preset)
        assertEquals("original", ToAsset.pickFile(asset, size = 1000.0, scale = 1.0, animate = false)?.preset)
    }

    @Test
    fun toAssetAFromPackDetailAndBFromBaseRow() {
        val server = FixtureServer()
        val client = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, site = SITE, cacheEnabled = false), server.transport, { NOW }, {})
        val enRow = server.json("l/en.").getJSONObject("stickers").getJSONArray("bongkkori-01-02")
        val packName = server.json("l/en.").getJSONObject("packs").getString("bongkkori-01")

        val a = client.getSync("bongkkori-01-02")!!
        assertEquals("bongkkori-01-02", a.id)
        assertEquals("sticker", a.kind)
        assertEquals(CollectionRef("bongkkori-01", packName), a.collection)
        assertEquals(enRow.getString(0), a.title)
        assertEquals((1 until enRow.length()).map { enRow.getString(it) }.filter { it.isNotEmpty() }, a.keywords)
        assertEquals("en", a.lang)
        assertNull("usage has only ko; an en Asset never shows another language", a.usage)
        // 움직임은 opt-in: 기본 Asset은 정지 그림만, 움직임은 주소 없는 힌트(motionAvailable)로만 알린다.
        assertFalse(a.animated)
        assertTrue(a.motionAvailable)
        assertEquals(listOf("original", "thumb", "discord", "discord", "telegram", "whatsapp", "whatsapp-tray", "slack"), a.files.map { it.preset })
        val moving = client.getSync("bongkkori-01-02", motion = KwayriMotion.INCLUDE)!!
        assertTrue(moving.animated)
        assertEquals(listOf("original", "thumb", "discord", "discord", "telegram", "whatsapp", "whatsapp-tray", "slack", "motion"), moving.files.map { it.preset })
        val motion = moving.files.first { it.preset == "motion" }
        assertEquals("$ORIGIN/media/bongkkori-01/kwayri-bongkkori-01-02.m.abf34bca.webp", motion.url)
        assertEquals(24920L, motion.bytes)
        assertEquals(360, motion.w)
        assertTrue(a.files.all { it.url.startsWith("$ORIGIN/media/bongkkori-01/") })
        assertEquals("png", a.files.first { it.preset == "whatsapp-tray" }.format)
        assertEquals("https://stickers.kwayri.ai/license", a.license.url)
        assertEquals("2026-11-01T19:49:11.270Z", a.credentials.firstPublished)
        assertEquals("$SITE/s/bongkkori-01-02", a.links.page)
        assertEquals("$SITE/embed/stickers/bongkkori-01-02", a.links.embed)
        assertEquals("$SITE/oembed?url=https%3A%2F%2Fsite.test%2Fs%2Fbongkkori-01-02", a.links.oembed)
        assertNull(a.variant)

        // B: search results are thumbnail-only base rows.
        val b = client.searchSync("hug").first { it.id == "bongkkori-01-02" }
        assertEquals(1, b.files.size)
        assertEquals("thumb", b.files[0].preset)
        assertEquals(180, b.files[0].w)
        assertNull(b.files[0].bytes)
        assertFalse(b.animated)
        assertTrue(b.motionAvailable)
        assertNull(b.usage)
        assertEquals("$SITE/license", b.license.url)
        assertEquals(a.title, b.title)

        // Korean client: usage in ko.
        val ko = KwayriClient(null, KwayriConfig(lang = "ko", origin = ORIGIN, cacheEnabled = false), FixtureServer().transport, { NOW }, {})
        val koAsset = ko.getSync("bongkkori-01-02")!!
        assertEquals("ko", koAsset.lang)
        assertEquals("안기고 싶을 때, 칭얼대며 안아 달라고 할 때", koAsset.usage)

        // Collections: names from the language file, cover decoded with the pack slug.
        val cols = client.collectionsSync()
        assertEquals(listOf("jureunat-01", "aengkol-01", "bongkkori-01"), cols.map { it.id })
        assertEquals(packName, cols[2].name)
        assertTrue(cols.all { it.cover!!.startsWith("$ORIGIN/media/${it.id}/kwayri-${it.id}-cover.") })
        assertEquals(24, client.collectionSync("aengkol-01")!!.stickers.size)
        assertNull(client.getSync("nope-01-01"))
        client.close()
        ko.close()
    }

    /** JS `core.test.mjs`의 'motion is opt-in'과 같은 내용. */
    @Test
    fun collectionIncludeReadsManifestsInParallel() {
        // 콜드 캐시 팩 열기(motion include): a:1 스티커의 매니페스트를 하나씩 기다리지 않고 동시 6개까지 나눠 읽는다(JS Promise.all과 같은 결과).
        val server = FixtureServer()
        val packIds = server.json("p/bongkkori-01.").getJSONArray("stickers").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }.filter { it.optInt("a", 0) == 1 }.map { it.getString("id") }
        }
        assertTrue("a:1 스티커가 7개 넘게 있어야 상한을 본다", packIds.size > 6)
        val real = server.file("variants/bongkkori-01-02/46dee7f7171d40b6").readBytes()
        val bodies = packIds.associateWith { sid ->
            if (sid == "bongkkori-01-02") real else "{\"v\":1,\"stickerId\":\"$sid\",\"revision\":1,\"variants\":[]}".toByteArray(Charsets.UTF_8)
        }
        val index = JSONObject().put("v", 1).put("stickers", JSONObject().also { st ->
            bodies.forEach { (sid, body) -> st.put(sid, JSONObject().put("revision", 1).put("manifest", KwayriClient.sha16(body)).put("count", 1)) }
        }).toString().toByteArray(Charsets.UTF_8)
        val indexHash = KwayriClient.sha16(index)
        val root = JSONObject(server.rootText()).put("variants", indexHash).toString().toByteArray(Charsets.UTF_8)
        server.overrides["/data/version.json"] = { HttpResponse(200, root) }
        server.overrides["/data/variants/index.$indexHash.json"] = { HttpResponse(200, index) }
        val live = java.util.concurrent.atomic.AtomicInteger(0)
        val peak = java.util.concurrent.atomic.AtomicInteger(0)
        bodies.forEach { (sid, body) ->
            server.overrides["/data/variants/$sid/${KwayriClient.sha16(body)}.json"] = {
                peak.accumulateAndGet(live.incrementAndGet()) { a, b -> maxOf(a, b) }
                Thread.sleep(150)
                live.decrementAndGet()
                HttpResponse(200, body)
            }
        }
        val client = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, site = SITE, cacheEnabled = false), server.transport, { NOW }, {})
        val pack = client.collectionSync("bongkkori-01", motion = KwayriMotion.INCLUDE)!!
        assertTrue("병렬로 읽는다(peak=${peak.get()})", peak.get() > 1)
        assertTrue("동시 6개 상한(peak=${peak.get()})", peak.get() <= 6)
        assertEquals(packIds.size, server.paths().count { it.matches(Regex("/data/variants/[^/]+/[0-9a-f]{16}[.]json")) })
        assertTrue(pack.stickers.first { it.id == "bongkkori-01-02" }.animated)
        assertTrue(pack.stickers.filter { it.id != "bongkkori-01-02" }.none { it.animated })
        client.close()
    }

    @Test
    fun motionIsOptIn() {
        // 공용 대조표의 팩 상세에는 움직이는 파일이 없고 a:1 표시만 있다.
        for (f in File(fixtures(), "data/p").listFiles()!!) {
            val arr = JSONObject(f.readText(Charsets.UTF_8)).getJSONArray("stickers")
            for (i in 0 until arr.length()) {
                val files = arr.getJSONObject(i).getJSONArray("files")
                for (j in 0 until files.length()) {
                    assertFalse("${f.name} ${arr.getJSONObject(i).getString("id")}", files.getJSONObject(j).optString("preset") in setOf("motion", "once", "sheet"))
                }
            }
        }
        val server = FixtureServer()
        val client = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, site = SITE, cacheEnabled = false), server.transport, { NOW }, {})
        val still = client.getSync("bongkkori-01-02")!!
        assertFalse(still.animated)
        assertTrue(still.motionAvailable)
        assertTrue(still.files.none { it.preset == "motion" })
        assertTrue("기본 get은 변형(움직임) 파일을 받지 않는다", server.paths().none { it.contains("/variants/") })
        assertFalse(client.getSync("aengkol-01-01")!!.motionAvailable)
        val pack = client.collectionSync("bongkkori-01")!!
        assertTrue(pack.stickers.all { !it.animated })
        assertTrue(server.paths().none { it.contains("/variants/") })

        val moving = client.getSync("bongkkori-01-02", motion = KwayriMotion.INCLUDE)!!
        assertTrue(moving.animated)
        assertTrue(moving.motionAvailable)
        val official = client.variantSync("bongkkori-01-02", "k-bongkkori-01-02")!!
        assertEquals(official.files.motion!!.url, moving.files.first { it.preset == "motion" }.url)
        assertEquals(official.files.motion!!.url, ToAsset.pickFile(moving, size = 64.0)?.url)
        assertEquals("정지 Asset은 animate를 켜 둬도 정지 그림", "thumb", ToAsset.pickFile(still, size = 64.0, scale = 2.0)?.preset)
        // "include"가 아닌 값은 기본값(정지 그림)이다.
        assertFalse(client.getSync("bongkkori-01-02", motion = "best")!!.animated)
        val packMoving = client.collectionSync("bongkkori-01", motion = KwayriMotion.INCLUDE)!!
        assertTrue(packMoving.stickers.first { it.id == "bongkkori-01-02" }.animated)
        assertFalse(packMoving.stickers.first { it.id == "bongkkori-01-01" }.animated)

        val found = client.searchSync("사랑")
        assertTrue(found.all { a -> !a.animated && a.files.all { it.preset == "thumb" } })
        val b = client.searchSync("hug").first { it.id == "bongkkori-01-02" }
        assertFalse(b.animated)
        assertTrue(b.motionAvailable)
        client.close()

        // 움직이는 파일이 남은 옛 팩 상세: 기본은 빼고, include면 그대로 둔다(옛 데이터 호환).
        val thumb = FixtureServer().json("b.").getJSONArray("stickers").let { arr ->
            (0 until arr.length()).map { arr.getJSONObject(it) }.first { it.getString("id") == "bongkkori-01-02" }.getString("t")
        }
        val legacy = JSONObject().put("id", "bongkkori-01-02").put("files", JSONArray()
            .put(JSONObject().put("f", thumb).put("w", 180).put("h", 180).put("preset", "thumb"))
            .put(JSONObject().put("f", "https://stickers.test/media/x.webp").put("w", 360).put("h", 360).put("preset", "motion")))
        val plain = ToAsset.fromPackSticker(legacy, null, null, null, ORIGIN, SITE)
        assertEquals(listOf("thumb"), plain.files.map { it.preset })
        assertTrue(plain.motionAvailable)
        assertFalse(plain.animated)
        val asked = ToAsset.fromPackSticker(legacy, null, null, null, ORIGIN, SITE, motion = KwayriMotion.INCLUDE)
        assertEquals(listOf("thumb", "motion"), asked.files.map { it.preset })
        assertTrue(asked.animated)
    }

    @Test
    fun variantsDecodeCodesBestOrderResolveAndCredits() {
        val server = FixtureServer()
        val storage = MemoryStorage()
        val client = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, storage = storage), server.transport, { NOW }, {})
        val list = client.variantsSync("bongkkori-01-02")
        assertEquals(listOf("v_alice_wave", "v_bob_hop", "k-bongkkori-01-02"), list.map { it.id })
        assertTrue(list[0].files.motion!!.url.startsWith("$ORIGIN/media/variants/"))
        assertEquals("once", list[0].files.once?.preset)
        assertEquals("poster", list[0].files.poster?.preset)
        assertEquals("alice", list[0].creator.handle)
        assertNull(list[0].frameDurationsMs)
        assertEquals(listOf(120, 180, 400, 180, 230, 800), list[2].frameDurationsMs)
        // The official motion is the same file as the sticker's own motion.
        assertEquals("$ORIGIN/media/bongkkori-01/kwayri-bongkkori-01-02.m.abf34bca.webp", list[2].files.motion!!.url)
        assertEquals(emptyList<Variant>(), client.variantsSync("aengkol-01-02"))

        val id = "bongkkori-01-02"
        assertNull(client.resolveVariantSync(id, animate = "off"))
        assertEquals("v_alice_wave", client.resolveVariantSync(id))
        assertEquals("v_bob_hop", client.resolveVariantSync(id, animate = "v_bob_hop"))
        assertNull(client.resolveVariantSync(id, animate = "v_gone"))
        assertEquals("v_bob_hop", client.resolveVariantSync(id, animate = "best", by = "u_bob"))
        repeat(20) {
            assertTrue(client.resolveVariantSync(id, animate = "random", previousVariantId = "v_alice_wave") != "v_alice_wave")
        }
        assertEquals("v_bob_spin", client.resolveVariantSync("aengkol-01-01", animate = "random", previousVariantId = "v_bob_spin"))
        assertEquals("once", playFile(list[0], repeat = KwayriRepeat.ONCE)?.preset)
        assertEquals("motion", playFile(list[1], repeat = KwayriRepeat.ONCE)?.preset)
        val credited = withVariant(client.getSync(id)!!, list[0], SITE)
        assertEquals("AI sticker by Kwayri · Animation by @alice", credited.attribution.text)
        assertEquals(
            "<a href=\"https://kwayri.ai\">AI sticker by Kwayri</a> · <a href=\"$SITE/@alice\">Animation by @alice</a>",
            credited.attribution.html
        )

        // Official variant (creatorId == "kwayri" or creator.official == true): no "Animation by" line, no /@kwayri link.
        val officialCredited = withVariant(client.getSync(id)!!, list[2], SITE)
        assertEquals("AI sticker by Kwayri", officialCredited.attribution.text)
        assertEquals("https://kwayri.ai", officialCredited.attribution.url)
        assertEquals("<a href=\"https://kwayri.ai\">AI sticker by Kwayri</a>", officialCredited.attribution.html)
        assertEquals(list[2], officialCredited.variant)

        val officialFlagVariant = list[0].copy(
            id = "v_official_flag",
            creatorId = "staff_1",
            creator = VariantCreator(id = "staff_1", handle = "staff", name = "Staff", official = true)
        )
        assertEquals("AI sticker by Kwayri", withVariant(client.getSync(id)!!, officialFlagVariant, SITE).attribution.text)
        assertEquals("Kwayri", KwayriVariants.creatorDisplayName(list[2]))
        assertEquals("Kwayri", KwayriVariants.creatorDisplayName(officialFlagVariant))

        // Anonymous contributor (no handle): never leaks internal creatorId (`cr_…`).
        val anonVariant = list[0].copy(
            id = "v_anon",
            creatorId = "cr_9f8a12",
            creator = VariantCreator(id = "cr_9f8a12", handle = null, name = null, official = false)
        )
        val anonCredited = withVariant(client.getSync(id)!!, anonVariant, SITE)
        assertEquals("AI sticker by Kwayri · Animation by a Kwayri animator", anonCredited.attribution.text)
        assertEquals(
            "<a href=\"https://kwayri.ai\">AI sticker by Kwayri</a> · <a href=\"$SITE\">Animation by a Kwayri animator</a>",
            anonCredited.attribution.html
        )
        assertFalse(anonCredited.attribution.text.contains("cr_9f8a12"))
        assertFalse(anonCredited.attribution.html.contains("cr_9f8a12"))
        assertNull(KwayriVariants.creatorDisplayName(anonVariant))

        // All 12 Android locale strings.xml files include the anonymous animator key.
        val resRoot = File(sdkRoot(), "android/stickers/src/main/res")
        val xmlFiles = resRoot.listFiles { f -> f.isDirectory && f.name.startsWith("values") }
            ?.map { File(it, "strings.xml") }
            ?.filter { it.isFile }
            ?: emptyList()
        assertEquals(12, xmlFiles.size)
        for (xml in xmlFiles) {
            assertTrue("${xml.parentFile?.name} must have kwayri_animation_by_anonymous", xml.readText(Charsets.UTF_8).contains("kwayri_animation_by_anonymous"))
        }

        // Immutable, fetched once (index + manifest, no query string), then offline from storage.
        val variantCalls = server.paths().filter { it.startsWith("/data/variants/") }
        assertEquals(variantCalls.toString(), 3, variantCalls.size) // index + 2 manifests
        assertTrue(variantCalls.none { it.contains("?") })
        client.close()
        val offline = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, storage = storage), FixtureServer(offline = true).transport, { NOW }, {})
        assertEquals("v_alice_wave", offline.resolveVariantSync(id))
        offline.close()

        // A plain draw never loads variant data.
        val plain = FixtureServer()
        val c2 = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, cacheEnabled = false), plain.transport, { NOW }, {})
        assertNotNull(c2.getSync("aengkol-01-01"))
        assertTrue(plain.paths().none { it.contains("/variants/") })
        c2.close()
    }

    @Test
    fun diskMediaLruEvictsOldestOverLimit() {
        val dir = Files.createTempDirectory("kwayri-test-").toFile()
        val cache = DiskMediaLruCache(File(dir, "media"), maxBytes = 100L)
        cache.put("https://example.com/1.webp", ByteArray(45) { 1 })
        cache.put("https://example.com/2.webp", ByteArray(45) { 2 })
        assertNotNull(cache.get("https://example.com/1.webp"))
        cache.put("https://example.com/3.webp", ByteArray(45) { 3 })
        assertTrue(cache.currentBytes() <= 100L)
        assertTrue(cache.contains("https://example.com/1.webp"))
        assertFalse(cache.contains("https://example.com/2.webp"))
        assertTrue(cache.contains("https://example.com/3.webp"))
        // Overwriting an entry keeps working (rename replaces the old file).
        cache.put("https://example.com/3.webp", ByteArray(10) { 9 })
        assertEquals(9.toByte(), cache.get("https://example.com/3.webp")!![0])
    }

    @Test
    fun keyStillUsesTheSameStaticDelivery() {
        val server = FixtureServer()
        val client = KwayriClient(null, KwayriConfig(lang = "en", origin = ORIGIN, key = "kw_pk_live_test", cacheEnabled = false), server.transport, { NOW }, {})
        assertTrue(client.isKeyMode)
        assertNotNull(client.getSync("aengkol-01-01"))
        assertTrue(client.searchSync("love").isNotEmpty())
        assertTrue(server.requests.all { it.first.startsWith("$ORIGIN/data/") })
        assertTrue(server.requests.none { it.second.containsKey("X-Kwayri-Key") })
        client.close()
    }
}

// --- Shared test helpers ---

internal const val ORIGIN = "https://stickers.test"
internal const val SITE = "https://site.test"
internal const val NOW = 1_800_000_000_000L
internal const val DAY = 24L * 60L * 60L * 1000L
internal const val HOUR = 60L * 60L * 1000L

internal fun sdkRoot(): File {
    var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
    repeat(6) {
        if (dir != null && File(dir, "docs/ASSET.md").isFile) return dir!!
        dir = dir?.parentFile
    }
    throw AssertionError("Could not locate SDK root from ${System.getProperty("user.dir")}")
}

internal fun fixtures(): File = File(sdkRoot(), "js/test/fixtures")

internal class MemoryStorage : KwayriStorage {
    val map = java.util.concurrent.ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun set(key: String, value: String) {
        map[key] = value
    }

    override fun delete(key: String) {
        map.remove(key)
    }
}

/**
 * Serves `js/test/fixtures/data` like the CDN: ETag on the root (304 for a matching If-None-Match), placeholder
 * images for `media/…`. Responses can be overridden per path; `offline` makes every request fail like a dropped network.
 */
internal class FixtureServer(@Volatile var offline: Boolean = false) {
    private val data = File(fixtures(), "data")
    private val still = File(fixtures(), "media-still.webp").readBytes()
    val requests = java.util.Collections.synchronizedList(ArrayList<Pair<String, Map<String, String>>>())
    val overrides = java.util.concurrent.ConcurrentHashMap<String, (Map<String, String>) -> HttpResponse>()

    fun paths(): List<String> = synchronized(requests) { requests.map { it.first.removePrefix(ORIGIN) } }

    fun clear() = requests.clear()

    /** The fixture file whose name starts with [prefix] (relative to data/). */
    fun file(prefix: String): File {
        val dir = File(data, prefix.substringBeforeLast('/', ""))
        val name = prefix.substringAfterLast('/')
        return dir.listFiles()!!.first { it.name.startsWith(name) }
    }

    fun json(prefix: String): JSONObject = JSONObject(file(prefix).readText(Charsets.UTF_8))

    fun rootText(): String = File(data, "version.json").readText(Charsets.UTF_8)

    val transport = object : HttpTransport {
        override fun get(url: String, headers: Map<String, String>): HttpResponse {
            requests.add(url to headers)
            if (offline) throw KwayriException(KwayriErrorCode.NETWORK, "offline")
            val path = url.removePrefix(ORIGIN).substringBefore('?')
            overrides[path]?.let { return it(headers) }
            if (path.startsWith("/media/")) return HttpResponse(200, still)
            if (path == "/data/version.json") {
                val body = rootText().toByteArray(Charsets.UTF_8)
                val etag = "\"" + KwayriClient.sha16(body) + "\""
                if (headers["If-None-Match"] == etag) return HttpResponse(304, ByteArray(0), mapOf("etag" to etag))
                return HttpResponse(200, body, mapOf("etag" to etag))
            }
            val f = File(data, path.removePrefix("/data/"))
            return if (path.startsWith("/data/") && f.isFile) HttpResponse(200, f.readBytes()) else HttpResponse(404, ByteArray(0))
        }
    }
}

internal fun waitUntil(timeoutMs: Long = 3000, condition: () -> Boolean): Boolean {
    val end = System.currentTimeMillis() + timeoutMs
    while (System.currentTimeMillis() < end) {
        if (condition()) return true
        Thread.sleep(10)
    }
    return condition()
}
