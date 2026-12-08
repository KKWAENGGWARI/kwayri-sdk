package ai.kwayri.stickers

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil

/**
 * Public delivery data → Asset (ASSET.md §2, same results as `js/src/asset.js`):
 * A = a pack-detail sticker (`data/p/<slug>.<H>.json`), B = a base row `{ id, t, a? }` (`data/b.<H>.json`).
 * Titles, keywords and pack names come from the one language file the client uses.
 */
object ToAsset {
    private val TRAILING_NUMBER = Regex("-\\d+$")
    private val EXTENSION = Regex("\\.(\\w+)(?:[?#].*)?$")

    /** 움직이는 파일 프리셋 — 기본 경로(opt-in 없음)에서는 Asset에 넣지 않는다(ASSET.md §1, §2 규칙 5–6). */
    private val MOTION_PRESETS = setOf("motion", "once", "sheet")

    /** [KwayriMotion.INCLUDE]일 때만 opt-in. 그 밖(null 포함)은 정지 그림 기본값. */
    internal fun wantsMotion(motion: String?): Boolean = motion == KwayriMotion.INCLUDE

    internal fun isMotionFile(f: AssetFile): Boolean = f.preset in MOTION_PRESETS

    /**
     * 기본은 움직이는 파일을 뺀다. opt-in이면 [motionFile](공식 움직임 `k-<id>`의 motion)을 preset "motion"으로 끝에 붙이고,
     * 이미 움직이는 파일이 있으면(옛 팩 상세) 그대로 둔다. opt-in인데 파일이 없으면 원래 files를 그대로 둔다.
     */
    internal fun applyMotion(files: List<AssetFile>, include: Boolean, motionFile: AssetFile?): List<AssetFile> {
        if (!include && motionFile == null) return files.filterNot { isMotionFile(it) }
        if (motionFile != null && files.none { isMotionFile(it) }) return files + motionFile.copy(preset = "motion")
        return files
    }

    internal fun formatFromUrl(url: String): String {
        return EXTENSION.find(url)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: "webp"
    }

    /** One file entry `{ f, w, h, bytes, preset }` → absolute AssetFile, or null when the code does not decode. */
    internal fun fileOf(ref: JSONObject?, owner: String, origin: String, presetOverride: String? = null): AssetFile? {
        if (ref == null) return null
        val url = MediaCode.mediaUrl(ref.optStringOrNull("f"), owner, origin) ?: return null
        return AssetFile(
            format = formatFromUrl(url),
            w = if (ref.has("w") && !ref.isNull("w")) ref.optInt("w", 0) else 0,
            h = if (ref.has("h") && !ref.isNull("h")) ref.optInt("h", 0) else 0,
            bytes = if (ref.has("bytes") && !ref.isNull("bytes")) ref.optLong("bytes") else null,
            url = url,
            preset = presetOverride ?: ref.optString("preset", "original")
        )
    }

    /**
     * A: a pack-detail sticker. [pack] is the base pack row (publishedAt), [lang] the language file or null.
     * Without a language-file row (drawing only, or no language file), the title comes from the sticker's `label`
     * following [chain] (ASSET.md §2 rule 2).
     */
    internal fun fromPackSticker(
        sticker: JSONObject,
        detail: PackDetail?,
        pack: BasePack?,
        lang: LangFile?,
        origin: String,
        site: String,
        chain: List<String> = emptyList(),
        motion: String? = null,
        motionFile: AssetFile? = null
    ): Asset {
        val id = sticker.getString("id")
        val raw = ArrayList<AssetFile>()
        val arr: JSONArray? = sticker.optJSONArray("files")
        if (arr != null) {
            for (i in 0 until arr.length()) fileOf(arr.optJSONObject(i), id, origin)?.let { raw.add(it) }
        }
        // 움직임 opt-in: 스티커의 a:1 표시(새 팩 상세) 또는 옛 팩 상세에 남은 움직이는 파일이 있으면 받을 수 있다.
        val motionAvailable = sticker.optInt("a", 0) == 1 || raw.any { isMotionFile(it) }
        val files = applyMotion(raw, wantsMotion(motion), motionFile)
        val text = textOf(id, lang, sticker.optJSONObject("label"), chain)
        val usage = sticker.optJSONObject("usage")?.optStringOrNull(text.lang)
        return buildAsset(
            id = id,
            lang = lang,
            text = text,
            usage = usage,
            animated = files.any { it.preset == "motion" },
            motionAvailable = motionAvailable,
            files = files,
            site = site,
            licenseUrl = detail?.json?.optStringOrNull("license"),
            firstPublished = pack?.publishedAt ?: detail?.json?.optStringOrNull("publishedAt")
        )
    }

    /**
     * B: a base row — thumbnail only, no usage. 움직임은 `motionAvailable`(a:1) 힌트로만 알린다.
     * [motionFile]은 opt-in으로 공식 움직임을 찾았을 때만(팩 상세 없이 base로 대신할 때) 끝에 붙는다.
     */
    internal fun fromBaseRow(
        row: BaseRow,
        pack: BasePack?,
        lang: LangFile?,
        origin: String,
        site: String,
        motionFile: AssetFile? = null
    ): Asset {
        val thumbs = ArrayList<AssetFile>(1)
        MediaCode.mediaUrl(row.t, row.id, origin)?.let { url ->
            thumbs.add(AssetFile(formatFromUrl(url), 180, 180, null, url, "thumb"))
        }
        val files = applyMotion(thumbs, false, motionFile)
        return buildAsset(
            id = row.id,
            lang = lang,
            text = textOf(row.id, lang, null, emptyList()),
            usage = null,
            animated = files.any { it.preset == "motion" },
            motionAvailable = row.a,
            files = files,
            site = site,
            licenseUrl = null,
            firstPublished = pack?.publishedAt
        )
    }

    private class Text(val title: String, val keywords: List<String>, val lang: String)

    private fun textOf(id: String, lang: LangFile?, label: JSONObject?, chain: List<String>): Text {
        val row = lang?.stickers?.get(id)
        val words = row?.drop(1)?.filter { it.isNotEmpty() } ?: emptyList()
        val own = if (row == null) chain.firstOrNull { label?.optStringOrNull(it) != null } else null
        val title = row?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: words.firstOrNull()
            ?: own?.let { label?.optStringOrNull(it) } ?: id
        val code = if (row != null) lang.from[id] ?: lang.lang else own ?: "ko"
        return Text(title, words, code)
    }

    private fun buildAsset(
        id: String,
        lang: LangFile?,
        text: Text,
        usage: String?,
        animated: Boolean,
        motionAvailable: Boolean,
        files: List<AssetFile>,
        site: String,
        licenseUrl: String?,
        firstPublished: String?
    ): Asset {
        val base = site.trimEnd('/')
        val slug = packOfSticker(id)
        val page = "$base/s/$id"
        return Asset(
            id = id,
            kind = "sticker",
            collection = CollectionRef(id = slug, name = lang?.packs?.get(slug) ?: slug),
            title = text.title,
            keywords = text.keywords,
            usage = usage,
            lang = text.lang,
            animated = animated,
            files = files,
            attribution = Attribution.DEFAULT,
            license = License(code = "kwayri-stickers", url = licenseUrl ?: "$base/license"),
            credentials = Credentials(c2pa = true, firstPublished = firstPublished),
            links = AssetLinks(
                page = page,
                embed = "$base/embed/stickers/$id",
                oembed = "$base/oembed?url=${LocaleChain.encodeUriComponent(page)}"
            ),
            variant = null,
            motionAvailable = motionAvailable
        )
    }

    fun pickFile(
        asset: Asset,
        size: Double? = null,
        scale: Double = 1.0,
        animate: Boolean = true
    ): AssetFile? {
        if (asset.files.isEmpty()) return null
        val motion = asset.files.firstOrNull { it.preset == "motion" }
        if (animate && motion != null) return motion
        // Display renditions only; platform presets (discord, telegram…) are for downloads.
        val still = asset.files.filter { it.preset == "original" || it.preset == "thumb" }.sortedBy { it.w }
        if (still.isEmpty()) return motion
        if (size == null || size <= 0.0) return still.firstOrNull { it.preset == "original" } ?: still.last()
        val need = ceil(size * (if (scale > 0.0) scale else 1.0)).toInt()
        return still.firstOrNull { it.w >= need } ?: still.last()
    }

    internal fun packOfSticker(id: String): String = id.replace(TRAILING_NUMBER, "")

    internal fun jsonArrayToStrings(arr: JSONArray?): List<String> {
        if (arr == null || arr.length() == 0) return emptyList()
        val list = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val s = arr.optString(i, "")
            if (s.isNotEmpty()) list.add(s)
        }
        return list
    }
}
