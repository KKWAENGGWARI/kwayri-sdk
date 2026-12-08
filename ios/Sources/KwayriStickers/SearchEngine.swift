import Foundation

enum SearchEngine {
    struct WithdrawnSet: Sendable {
        let stickers: Set<String>
        let packs: Set<String>
        let variants: Set<String>

        init(stickers: Set<String> = [], packs: Set<String> = [], variants: Set<String> = []) {
            self.stickers = stickers
            self.packs = packs
            self.variants = variants
        }

        func isWithdrawn(_ stickerId: String, packSlug: String? = nil) -> Bool {
            let slug = packSlug ?? ToAsset.packOfSticker(stickerId)
            return stickers.contains(stickerId) || packs.contains(slug)
        }

        func isVariantWithdrawn(_ variantId: String) -> Bool {
            variants.contains(variantId)
        }
    }

    /// The words a sticker is found by: a language-file row `[title, ...keywords]` → keywords, then the title,
    /// without repeats (CACHE.md §6 step 2, JS `wordsIn`).
    static func wordsIn(_ entry: [String]?) -> [String] {
        guard let entry, !entry.isEmpty else { return [] }
        var words: [String] = []
        var seen = Set<String>()
        for word in Array(entry.dropFirst()) + [entry[0]] {
            let key = word.isEmpty ? "" : LocaleChain.fold(word).trimmingCharacters(in: .whitespacesAndNewlines)
            if !key.isEmpty && seen.insert(key).inserted {
                words.append(word)
            }
        }
        return words
    }

    private static let queryPunct = Set<Character>(["!", "?", ",", ".", ";", ":", "~", "…", "、", "。"])

    private static func cleanQuery(_ query: String) -> String {
        let raw = LocaleChain.fold(query).trimmingCharacters(in: .whitespacesAndNewlines)
        guard !raw.isEmpty else { return "" }
        let replaced = String(raw.map { queryPunct.contains($0) ? Character(" ") : $0 })
        let parts = replaced.split(whereSeparator: { $0.isWhitespace })
        let cleaned = parts.joined(separator: " ")
        return cleaned.isEmpty ? raw : cleaned
    }

    private static func matchWord(_ word: String, needle: String, spaced: String) -> Int {
        if utf16Equals(word, needle) { return 0 }
        if utf16HasPrefix(word, needle) { return 1 }
        if utf16Contains(word, spaced) { return 2 }
        if utf16Contains(word, needle) { return 3 }
        return -1
    }

    /// Ranks base rows (index order) for `query` (CACHE.md §6 steps 1–5, JS `rank`). Withdrawn rows are left out.
    /// `folded[id]` = that sticker's words (`wordsIn`) already folded once; `foldedPacks[slug]` = folded pack name.
    static func rank(
        ids: [String],
        query: String,
        folded: [String: [String]],
        foldedPacks: [String: String],
        withdrawn: WithdrawnSet
    ) -> [String] {
        let needle = cleanQuery(query)
        guard !needle.isEmpty else { return [] }
        let spaced = " " + needle
        let tokens: [String]? = needle.contains(" ") ? needle.split(separator: " ").map(String.init) : nil
        let spacedTokens: [String]? = tokens?.map { " " + $0 }

        var scored: [(score: Int, order: Int, id: String)] = []
        for (order, id) in ids.enumerated() {
            if withdrawn.isWithdrawn(id) { continue }
            var best = Int.max
            let words = folded[id] ?? []
            for (i, w) in words.enumerated() {
                let r = matchWord(w, needle: needle, spaced: spaced)
                if r >= 0 {
                    best = min(best, r * 100 + i)
                }
            }
            var cachedPackName: String? = nil
            func getPackName() -> String {
                if let p = cachedPackName { return p }
                let p = foldedPacks[ToAsset.packOfSticker(id)] ?? ""
                cachedPackName = p
                return p
            }
            if best == Int.max, let tokens, let spacedTokens {
                var total = 0
                var ok = true
                for t in 0..<tokens.count {
                    let tok = tokens[t]
                    let sp = spacedTokens[t]
                    var tb = Int.max
                    for (i, w) in words.enumerated() {
                        let r = matchWord(w, needle: tok, spaced: sp)
                        if r >= 0 {
                            tb = min(tb, r * 10 + min(i, 9))
                        }
                    }
                    if tb == Int.max, utf16Contains(getPackName(), tok) {
                        tb = 40
                    }
                    if tb == Int.max {
                        ok = false
                        break
                    }
                    total += tb
                }
                if ok {
                    best = 400 + min(total, 99)
                }
            }
            if best == Int.max, utf16Contains(getPackName(), needle) {
                best = 500
            }
            if best != Int.max {
                scored.append((best, order, id))
            }
        }
        scored.sort { a, b in a.score != b.score ? a.score < b.score : a.order < b.order }
        return scored.map(\.id)
    }

    /// Full search with emotion filter and paging (CACHE.md §6 steps 5–6).
    /// The emotion filter runs the chip's `q` (else `label`); with a query too, the query's order among those.
    static func search(
        ids: [String],
        query: String,
        emotionId: String?,
        lang: ToAsset.LangFile,
        withdrawn: WithdrawnSet,
        offset: Int = 0,
        limit: Int = 48
    ) -> [String] {
        func ranked(_ q: String) -> [String] {
            rank(ids: ids, query: q, folded: lang.foldedWords, foldedPacks: lang.foldedPacks, withdrawn: withdrawn)
        }
        let hasQuery = !LocaleChain.fold(query).trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
        let emotion = emotionId?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        let results: [String]
        if !emotion.isEmpty {
            let chipMatches = lang.chips.first(where: { $0.id == emotion }).map { ranked($0.q ?? $0.label) } ?? []
            if hasQuery {
                let allowed = Set(chipMatches)
                results = ranked(query).filter { allowed.contains($0) }
            } else {
                results = chipMatches
            }
        } else if hasQuery {
            results = ranked(query)
        } else {
            results = []
        }
        let safeOffset = max(0, offset)
        let safeLimit = max(0, limit)
        if safeOffset >= results.count || safeLimit == 0 { return [] }
        // No `offset + limit`: both come from the app and may be Int.max.
        let take = min(safeLimit, results.count - safeOffset)
        return Array(results[safeOffset..<(safeOffset + take)])
    }

    /// One emotion chip of a language file (CACHE.md §2.3): `q` is the search text when it differs from `label`.
    struct ChipEntry: Sendable {
        let id: String
        let label: String
        let q: String?
    }

    // UTF-16 code unit matching so NFKC-normalized Hangul Jamo (e.g. "고마워ㅠ" -> LV + V)
    // matches JS String.prototype.startsWith/includes and Kotlin String exactly.
    private static func utf16Equals(_ a: String, _ b: String) -> Bool {
        a.utf16.elementsEqual(b.utf16)
    }

    private static func utf16HasPrefix(_ haystack: String, _ needle: String) -> Bool {
        let h = haystack.utf16
        let n = needle.utf16
        guard n.count <= h.count else { return false }
        return h.prefix(n.count).elementsEqual(n)
    }

    private static func utf16Contains(_ haystack: String, _ needle: String) -> Bool {
        let h = Array(haystack.utf16)
        let n = Array(needle.utf16)
        guard !n.isEmpty else { return true }
        guard n.count <= h.count else { return false }
        let limit = h.count - n.count
        for start in 0...limit {
            if h[start] == n[0] {
                var matched = true
                for j in 1..<n.count where h[start + j] != n[j] {
                    matched = false
                    break
                }
                if matched { return true }
            }
        }
        return false
    }
}
