package ai.kwayri.stickers

import android.os.LocaleList
import java.text.Normalizer
import java.util.Locale

/**
 * Languages and the fallback chain (ASSET.md §3, same rules as `js/src/lang.js`).
 * The catalog's own list (root `version.json` `langs`) wins once known, so a language file published later is
 * used without a new SDK; [SUPPORTED_LOCALES] covers the first run and the picker strings.
 */
object LocaleChain {
    val SUPPORTED_LOCALES: List<String> = listOf(
        "ko", "en", "ja", "zh-Hans", "zh-Hant", "es", "pt-BR", "fr", "de", "id", "th", "vi"
    )

    /** Legacy ISO 639 codes Java/Android may still report. */
    private val LEGACY = mapOf("in" to "id", "iw" to "he", "ji" to "yi")

    /** One tag → one language of [list], or null (ASSET.md §3 steps 1–5). */
    fun matchLanguage(tag: String?, list: Collection<String> = SUPPORTED_LOCALES): String? {
        val raw = tag?.trim()?.replace('_', '-') ?: return null
        if (raw.isEmpty()) return null
        if (raw in list) return raw
        var low = raw.lowercase(Locale.ROOT)
        val first = low.substringBefore('-')
        LEGACY[first]?.let { low = it + low.substring(first.length) }
        list.firstOrNull { it.lowercase(Locale.ROOT) == low }?.let { return it }
        if (low == "zh" || low.startsWith("zh-")) {
            val zh = if (Regex("hant|tw|hk|mo").containsMatchIn(low)) "zh-Hant" else "zh-Hans"
            return if (zh in list) zh else null
        }
        if (low.startsWith("pt") && "pt-BR" in list) return "pt-BR"
        val base = low.substringBefore('-')
        return list.firstOrNull { it.lowercase(Locale.ROOT).substringBefore('-') == base }
    }

    /** First tag that matches [list]; otherwise `en` (or the first language of the list). */
    fun pickLanguage(tags: List<String>, list: Collection<String> = SUPPORTED_LOCALES): String {
        for (tag in tags) matchLanguage(tag, list)?.let { return it }
        return if ("en" in list || list.isEmpty()) "en" else list.first()
    }

    /** `[matched, its first subtag, en, ko]` without repeats (ASSET.md §3). */
    fun languageChain(lang: String?, list: Collection<String> = SUPPORTED_LOCALES): List<String> {
        val first = matchLanguage(lang, list)
        val raw = if (first != null) listOf(first, first.substringBefore('-'), "en", "ko") else listOf("en", "ko")
        return raw.distinct()
    }

    fun pickLocale(tag: String?): String? = matchLanguage(tag)

    fun buildChain(tag: String?): List<String> = languageChain(tag)

    /** The device's preferred language tags, in order. Never throws. */
    fun deviceTags(): List<String> {
        val out = ArrayList<String>()
        try {
            val locales = LocaleList.getDefault()
            for (i in 0 until locales.size()) {
                locales[i]?.toLanguageTag()?.let { out.add(it) }
            }
        } catch (_: Throwable) {
        }
        if (out.isEmpty()) {
            try {
                out.add(Locale.getDefault().toLanguageTag())
            } catch (_: Throwable) {
            }
        }
        return out
    }

    fun detectDeviceLocale(): String = pickLanguage(deviceTags())

    fun fold(input: String): String {
        return Normalizer.normalize(input, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    }

    fun encodeUriComponent(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) ||
                (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) ||
                c == '-'.code || c == '_'.code || c == '.'.code ||
                c == '!'.code || c == '~'.code || c == '*'.code ||
                c == '\''.code || c == '('.code || c == ')'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(HEX[(c ushr 4) and 0x0F])
                sb.append(HEX[c and 0x0F])
            }
        }
        return sb.toString()
    }

    private val HEX = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'A', 'B', 'C', 'D', 'E', 'F'
    )
}
