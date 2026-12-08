package ai.kwayri.stickers

import org.json.JSONArray
import org.json.JSONObject

/**
 * Public delivery v2 files (CACHE.md §2): root `data/version.json`, base `data/b.<H>.json`,
 * language file `data/l/<L>.<H>.json`, pack detail `data/p/<slug>.<H>.json`.
 * Parsers return null for anything that does not have the contract shape (the caller then keeps the last good copy).
 */
internal class RootDoc(
    val json: JSONObject,
    val base: String,
    val langs: Map<String, String>,
    val withdrawn: String?,
    val variants: String?,
    /** Optional origin (https) for every data file but the root and for images; null = the client origin. */
    val files: String?
) {
    companion object {
        /**
         * Delivery format and its root address are frozen together (DELIVERY.md §6): format 2 lives at
         * `data/version.json` forever; an incompatible format gets a new root path, never this one.
         * Same table as js/test/fixtures/delivery-roots.json (checked by KwayriSdkTest).
         */
        const val VERSION = 2
        const val PATH = "data/version.json"

        /** null when the object is not a root of the supported version (`v` checked separately by the caller). */
        fun parse(json: JSONObject): RootDoc? {
            val base = json.optString("base", "").takeIf { HASH.matches(it) } ?: return null
            val langsObj = json.optJSONObject("langs") ?: return null
            val langs = LinkedHashMap<String, String>()
            for (k in langsObj.keys()) {
                val h = langsObj.optString(k, "")
                if (HASH.matches(h) && LANG_CODE.matches(k)) langs[k] = h
            }
            if (langs.isEmpty()) return null
            val withdrawn = json.optString("withdrawn", "").takeIf { it.isNotBlank() && SAFE_TOKEN.matches(it) }
            val variants = json.optString("variants", "").takeIf { HASH.matches(it) }
            val files = json.optString("files", "").trim().trimEnd('/')
                .takeIf { FILES_ORIGIN.matches(it) }
            return RootDoc(json, base, langs, withdrawn, variants, files)
        }
    }
}

internal class BasePack(
    val slug: String,
    val cover: String?,
    val count: Int,
    val animated: Boolean,
    val publishedAt: String?,
    val detail: String?
)

internal class BaseRow(val id: String, val t: String?, val a: Boolean) {
    val slug: String = ToAsset.packOfSticker(id)
}

internal class BaseFile(val hash: String?, val packs: List<BasePack>, val stickers: List<BaseRow>) {
    val packBySlug: Map<String, BasePack> = packs.associateBy { it.slug }
    val rowById: Map<String, BaseRow> = stickers.associateBy { it.id }
    val ids: List<String> = stickers.map { it.id }

    companion object {
        fun parse(json: JSONObject, hash: String?): BaseFile? {
            if (json.optInt("v", -1) != RootDoc.VERSION) return null
            val packsArr = json.optJSONArray("packs") ?: return null
            val stickersArr = json.optJSONArray("stickers") ?: return null
            val packs = ArrayList<BasePack>(packsArr.length())
            for (i in 0 until packsArr.length()) {
                val p = packsArr.optJSONObject(i) ?: continue
                val slug = p.optString("slug", "").takeIf { it.isNotBlank() } ?: continue
                packs.add(
                    BasePack(
                        slug = slug,
                        cover = p.optStringOrNull("cover"),
                        count = p.optInt("count", 0),
                        animated = p.optBoolean("animated", false),
                        publishedAt = p.optStringOrNull("publishedAt"),
                        detail = p.optStringOrNull("detail")?.takeIf { HASH.matches(it) }
                    )
                )
            }
            val rows = ArrayList<BaseRow>(stickersArr.length())
            for (i in 0 until stickersArr.length()) {
                val r = stickersArr.optJSONObject(i) ?: continue
                val id = r.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                rows.add(BaseRow(id, r.optStringOrNull("t"), r.optInt("a", 0) == 1))
            }
            return BaseFile(hash, packs, rows)
        }
    }
}

internal class Chip(val id: String, val label: String, val q: String?, val s: String?)

internal class LangFile(
    val lang: String,
    val hash: String?,
    val packs: Map<String, String>,
    val chips: List<Chip>,
    val stickers: Map<String, List<String>>,
    val from: Map<String, String>
) {
    /** Search words per sticker (CACHE.md §6 order), folded once when the file is first searched. */
    val searchWords: Map<String, List<String>> by lazy {
        val out = HashMap<String, List<String>>(stickers.size * 2)
        for ((id, row) in stickers) out[id] = SearchEngine.wordsIn(row).map { LocaleChain.fold(it) }
        out
    }

    /** Folded pack names (the score-300 fallback). */
    val foldedPacks: Map<String, String> by lazy { packs.mapValues { LocaleChain.fold(it.value) } }

    companion object {
        fun parse(json: JSONObject, hash: String?, expectLang: String?): LangFile? {
            if (json.optInt("v", -1) != RootDoc.VERSION) return null
            val lang = json.optString("lang", "").takeIf { it.isNotBlank() } ?: return null
            if (expectLang != null && lang != expectLang) return null
            val stickersObj = json.optJSONObject("stickers") ?: return null
            val stickers = HashMap<String, List<String>>(stickersObj.length() * 2)
            for (id in stickersObj.keys()) {
                val arr = stickersObj.optJSONArray(id) ?: continue
                val words = ArrayList<String>(arr.length())
                for (i in 0 until arr.length()) words.add(arr.optString(i, ""))
                stickers[id] = words
            }
            val packs = HashMap<String, String>()
            json.optJSONObject("packs")?.let { obj ->
                for (slug in obj.keys()) obj.optString(slug, "").takeIf { it.isNotBlank() }?.let { packs[slug] = it }
            }
            val chips = ArrayList<Chip>()
            json.optJSONArray("chips")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val c = arr.optJSONObject(i) ?: continue
                    val id = c.optString("id", "").takeIf { it.isNotBlank() } ?: continue
                    val label = c.optString("label", "").ifBlank { id }
                    chips.add(Chip(id, label, c.optStringOrNull("q"), c.optStringOrNull("s")))
                }
            }
            val from = HashMap<String, String>()
            json.optJSONObject("from")?.let { obj ->
                for (id in obj.keys()) obj.optString(id, "").takeIf { it.isNotBlank() }?.let { from[id] = it }
            }
            return LangFile(lang, hash, packs, chips, stickers, from)
        }
    }
}

/** Pack detail: kept as JSON (small, read on demand). */
internal class PackDetail(val slug: String, val hash: String?, val json: JSONObject) {
    val stickers: JSONArray = json.optJSONArray("stickers") ?: JSONArray()

    fun sticker(id: String): JSONObject? {
        for (i in 0 until stickers.length()) {
            val s = stickers.optJSONObject(i) ?: continue
            if (s.optString("id") == id) return s
        }
        return null
    }

    companion object {
        fun parse(json: JSONObject, hash: String?, expectSlug: String?): PackDetail? {
            if (json.optInt("v", -1) != RootDoc.VERSION) return null
            val slug = json.optString("slug", "").takeIf { it.isNotBlank() } ?: return null
            if (expectSlug != null && slug != expectSlug) return null
            if (json.optJSONArray("stickers") == null) return null
            return PackDetail(slug, hash, json)
        }
    }
}

internal val HASH = Regex("^[0-9a-f]{16}$")
private val LANG_CODE = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")
private val SAFE_TOKEN = Regex("^[A-Za-z0-9_-]{1,64}$")
private val FILES_ORIGIN = Regex("^https://[A-Za-z0-9.-]+(:[0-9]{1,5})?(/[A-Za-z0-9._~/-]*)?$")

internal fun JSONObject.optStringOrNull(name: String): String? {
    if (!has(name) || isNull(name)) return null
    return optString(name, "").takeIf { it.isNotBlank() }
}
