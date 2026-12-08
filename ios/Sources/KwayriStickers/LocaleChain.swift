import Foundation

public enum LocaleChain {
    public static let supportedLocales: [String] = [
        "ko", "en", "ja", "zh-Hans", "zh-Hant", "es", "pt-BR", "fr", "de", "id", "th", "vi"
    ]

    /// Matches a language tag to one language of `list` (ASSET.md §3 — same as JS `matchLanguage`).
    /// `list` is the root `langs` once known, otherwise the 12 built-in languages.
    public static func pickLocale(_ tag: String?, list: [String] = supportedLocales) -> String? {
        guard let raw = tag?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
            return nil
        }
        if list.contains(raw) { return raw }
        let lower = raw.replacingOccurrences(of: "_", with: "-").lowercased()
        if let exact = list.first(where: { $0.lowercased() == lower }) {
            return exact
        }
        if lower.hasPrefix("zh") {
            let isHant = lower.contains("hant") || lower.contains("tw") || lower.contains("hk") || lower.contains("mo")
            let target = isHant ? "zh-Hant" : "zh-Hans"
            return list.contains(target) ? target : nil
        }
        if lower.hasPrefix("pt"), list.contains("pt-BR") {
            return "pt-BR"
        }
        var base = String(lower.split(separator: "-").first ?? "")
        // Legacy Java/Android code for Indonesian.
        if base == "in" { base = "id" }
        return list.first(where: { String($0.lowercased().split(separator: "-").first ?? "") == base })
    }

    /// `[matched, its first subtag, "en", "ko"]` without repeats; `["en", "ko"]` when nothing matches.
    public static func buildChain(_ tag: String?, list: [String] = supportedLocales) -> [String] {
        var result: [String] = []
        func add(_ code: String) {
            if !code.isEmpty && !result.contains(code) { result.append(code) }
        }
        if let picked = pickLocale(tag, list: list) {
            add(picked)
            add(String(picked.split(separator: "-").first ?? ""))
        }
        add("en")
        add("ko")
        return result
    }

    /// The first device-preferred language that matches `list`, else `en` (or the first of `list`).
    public static func detectDeviceLocale(
        _ preferred: [String] = Locale.preferredLanguages,
        list: [String] = supportedLocales
    ) -> String {
        for tag in preferred {
            if let picked = pickLocale(tag, list: list) {
                return picked
            }
        }
        if list.contains("en") { return "en" }
        return list.first ?? "en"
    }

    /// CACHE.md §6 normalization: NFKC + locale-independent lowercase.
    public static func fold(_ text: String) -> String {
        text.precomposedStringWithCompatibilityMapping.lowercased()
    }

    /// Matches JavaScript `encodeURIComponent` exactly.
    public static func encodeURIComponent(_ value: String) -> String {
        let bytes = Array(value.utf8)
        let hex = Array("0123456789ABCDEF".utf8)
        var out = String()
        out.reserveCapacity(bytes.count * 2)
        for b in bytes {
            let isUnreserved = (b >= 65 && b <= 90)
                || (b >= 97 && b <= 122)
                || (b >= 48 && b <= 57)
                || b == 45 || b == 95 || b == 46
                || b == 33 || b == 126 || b == 42
                || b == 39 || b == 40 || b == 41
            if isUnreserved {
                out.append(Character(UnicodeScalar(b)))
            } else {
                out.append("%")
                out.append(Character(UnicodeScalar(hex[Int((b >> 4) & 0x0F)])))
                out.append(Character(UnicodeScalar(hex[Int(b & 0x0F)])))
            }
        }
        return out
    }
}
