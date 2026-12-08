package ai.kwayri.stickers

/**
 * Keyword search (CACHE.md §6) — the same ranking as stickers.kwayri.ai and `js/src/search.js` (`wordsIn` + `rank`).
 */
object SearchEngine {
    internal data class WithdrawnSet(
        val stickers: Set<String> = emptySet(),
        val packs: Set<String> = emptySet(),
        val variants: Set<String> = emptySet()
    ) {
        fun isWithdrawn(stickerId: String, packSlug: String = ToAsset.packOfSticker(stickerId)): Boolean {
            return stickerId in stickers || packSlug in packs
        }

        fun isVariantWithdrawn(variantId: String): Boolean {
            return variantId in variants
        }
    }

    /** The words a sticker is found by: a language-file row [title, ...keywords] → keywords, then the title, without repeats. */
    internal fun wordsIn(entry: List<String>?): List<String> {
        if (entry.isNullOrEmpty()) return emptyList()
        val words = ArrayList<String>(entry.size)
        val seen = HashSet<String>()
        val ordered = entry.subList(1, entry.size) + entry[0]
        for (word in ordered) {
            val key = LocaleChain.fold(word).trim()
            if (key.isNotEmpty() && seen.add(key)) words.add(word)
        }
        return words
    }

    /** [ids] in base (index) order → matching ids, best first; equal scores keep base order. */
    internal fun rank(
        ids: List<String>,
        query: String,
        words: (String) -> List<String>,
        names: Map<String, String>
    ): List<String> = rankFolded(
        ids,
        query,
        { id -> words(id).map { LocaleChain.fold(it) } },
        { slug -> names[slug]?.let { LocaleChain.fold(it) } }
    )

    private val PUNCT_REGEX = Regex("[!?,.;:~…、。]+")
    private val SPACE_REGEX = Regex("\\s+")

    private fun cleanQuery(query: String): String {
        val raw = LocaleChain.fold(query).trim()
        if (raw.isEmpty()) return ""
        val cleaned = PUNCT_REGEX.replace(raw, " ").trim().replace(SPACE_REGEX, " ")
        return cleaned.ifEmpty { raw }
    }

    private fun matchWord(word: String, needle: String, spaced: String): Int = when {
        word == needle -> 0
        word.startsWith(needle) -> 1
        word.contains(spaced) -> 2
        word.contains(needle) -> 3
        else -> -1
    }

    /** Same as [rank] with words and pack names already folded (language files fold once, not per keystroke). */
    internal fun rankFolded(
        ids: List<String>,
        query: String,
        foldedWords: (String) -> List<String>?,
        foldedName: (String) -> String?
    ): List<String> {
        val needle = cleanQuery(query)
        if (needle.isEmpty()) return emptyList()
        val spaced = " $needle"
        val tokens = if (' ' in needle) needle.split(' ') else null
        val spacedTokens = tokens?.map { " $it" }
        val scored = ArrayList<Pair<Int, String>>()
        for (id in ids) {
            val list = foldedWords(id) ?: emptyList()
            var best = Int.MAX_VALUE
            for (i in list.indices) {
                val r = matchWord(list[i], needle, spaced)
                if (r >= 0) best = minOf(best, r * 100 + i)
            }
            var packName: String? = null
            fun getPackName(): String {
                if (packName == null) packName = foldedName(ToAsset.packOfSticker(id)) ?: ""
                return packName!!
            }
            if (best == Int.MAX_VALUE && tokens != null && spacedTokens != null) {
                var total = 0
                var ok = true
                for (t in tokens.indices) {
                    val tok = tokens[t]
                    val sp = spacedTokens[t]
                    var tb = Int.MAX_VALUE
                    for (i in list.indices) {
                        val r = matchWord(list[i], tok, sp)
                        if (r >= 0) tb = minOf(tb, r * 10 + minOf(i, 9))
                    }
                    if (tb == Int.MAX_VALUE && getPackName().contains(tok)) tb = 40
                    if (tb == Int.MAX_VALUE) {
                        ok = false
                        break
                    }
                    total += tb
                }
                if (ok) best = 400 + minOf(total, 99)
            }
            if (best == Int.MAX_VALUE && getPackName().contains(needle)) {
                best = 500
            }
            if (best != Int.MAX_VALUE) scored.add(best to id)
        }
        // sortedBy is stable: ties keep base order.
        return scored.sortedBy { it.first }.map { it.second }
    }

    /**
     * Full search: query and/or emotion chip filter (the chip's `q`, else its `label`, run through [rank];
     * with a query, the intersection in query order), withdrawn removed, then offset/limit.
     */
    internal fun search(
        ids: List<String>,
        query: String,
        emotionId: String?,
        lang: LangFile?,
        withdrawn: WithdrawnSet,
        offset: Int = 0,
        limit: Int = 48
    ): List<String> {
        val words: (String) -> List<String>? = { id -> lang?.searchWords?.get(id) }
        val names: (String) -> String? = { slug -> lang?.foldedPacks?.get(slug) }
        val hasQuery = LocaleChain.fold(query).trim().isNotEmpty()
        val emotion = emotionId?.trim()?.takeIf { it.isNotEmpty() }
        val results: List<String> = when {
            emotion != null -> {
                val chip = lang?.chips?.firstOrNull { it.id == emotion }
                val byChip = if (chip != null) rankFolded(ids, chip.q ?: chip.label, words, names) else emptyList()
                if (!hasQuery) {
                    byChip
                } else {
                    val allowed = byChip.toHashSet()
                    rankFolded(ids, query, words, names).filter { it in allowed }
                }
            }
            hasQuery -> rankFolded(ids, query, words, names)
            else -> emptyList()
        }
        val visible = results.filter { !withdrawn.isWithdrawn(it) }
        val from = offset.coerceAtLeast(0)
        val count = limit.coerceAtLeast(0)
        if (from >= visible.size || count == 0) return emptyList()
        val take = minOf(count, visible.size - from)
        return visible.subList(from, from + take)
    }
}
