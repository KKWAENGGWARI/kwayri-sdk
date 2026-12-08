package ai.kwayri.stickers

import android.content.Context
import android.content.res.Configuration
import java.util.Locale

internal class PickerStrings(
    private val context: Context,
    lang: String
) {
    private val localizedContext: Context = resolveLocalizedContext(context, lang)

    val searchPlaceholder: String get() = get(R.string.kwayri_search_placeholder)
    val searchLabel: String get() = get(R.string.kwayri_search_label)
    val clear: String get() = get(R.string.kwayri_clear)
    val recent: String get() = get(R.string.kwayri_recent)
    val all: String get() = get(R.string.kwayri_all)
    val noResultsHint: String get() = get(R.string.kwayri_no_results_hint)
    val loadError: String get() = get(R.string.kwayri_load_error)
    val offline: String get() = get(R.string.kwayri_offline)
    val retry: String get() = get(R.string.kwayri_retry)
    val loading: String get() = get(R.string.kwayri_loading)
    val still: String get() = get(R.string.kwayri_still)
    val animationByAnonymous: String get() = get(R.string.kwayri_animation_by_anonymous)

    fun noResults(query: String): String = format(R.string.kwayri_no_results, query)
    fun stickerLabel(title: String): String = format(R.string.kwayri_sticker_label, title)
    fun packLabel(name: String): String = format(R.string.kwayri_pack_label, name)
    fun animationBy(name: String): String = format(R.string.kwayri_animation_by, name)

    /** Accessible label for a variant cell: official → Kwayri, handle → `@handle`, anonymous → localized key (never `creatorId`). */
    fun variantLabel(variant: Variant): String {
        val who = KwayriVariants.creatorDisplayName(variant)
        return if (who != null) animationBy(who) else animationByAnonymous
    }

    private fun get(resId: Int): String {
        return try {
            localizedContext.getString(resId)
        } catch (_: Throwable) {
            context.getString(resId)
        }
    }

    private fun format(resId: Int, arg: String): String {
        return try {
            localizedContext.getString(resId, arg)
        } catch (_: Throwable) {
            context.getString(resId, arg)
        }
    }

    companion object {
        private fun resolveLocalizedContext(context: Context, lang: String): Context {
            val picked = LocaleChain.pickLocale(lang) ?: "en"
            val locale = when (picked) {
                "zh-Hans" -> Locale.forLanguageTag("zh-Hans")
                "zh-Hant" -> Locale.forLanguageTag("zh-Hant")
                "pt-BR" -> Locale.forLanguageTag("pt-BR")
                "id" -> Locale.forLanguageTag("id")
                else -> Locale.forLanguageTag(picked)
            }
            return try {
                val cfg = Configuration(context.resources.configuration)
                cfg.setLocale(locale)
                context.createConfigurationContext(cfg)
            } catch (_: Throwable) {
                context
            }
        }
    }
}
