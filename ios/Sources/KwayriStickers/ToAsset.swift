import Foundation

public enum ToAsset {
    /// One language file `data/l/<L>.<H>.json` (CACHE.md §2.3), parsed once.
    struct LangFile: Sendable {
        let lang: String
        let packs: [String: String]
        let chips: [SearchEngine.ChipEntry]
        let stickers: [String: [String]]
        let from: [String: String]
        /// Search words per sticker (`wordsIn` order), folded once when the file is read (CACHE.md §6).
        let foldedWords: [String: [String]]
        let foldedPacks: [String: String]

        init(lang: String, packs: [String: String] = [:], chips: [SearchEngine.ChipEntry] = [], stickers: [String: [String]] = [:], from: [String: String] = [:]) {
            self.lang = lang
            self.packs = packs
            self.chips = chips
            self.stickers = stickers
            self.from = from
            var folded: [String: [String]] = [:]
            folded.reserveCapacity(stickers.count)
            for (id, row) in stickers {
                folded[id] = SearchEngine.wordsIn(row).map(LocaleChain.fold)
            }
            self.foldedWords = folded
            self.foldedPacks = packs.mapValues(LocaleChain.fold)
        }

        init?(json: [String: Any]) {
            guard let lang = nonEmptyString(json["lang"]), let rows = json["stickers"] as? [String: Any] else { return nil }
            var stickers: [String: [String]] = [:]
            stickers.reserveCapacity(rows.count)
            for (id, value) in rows {
                if let arr = value as? [Any] {
                    stickers[id] = arr.map { ($0 as? String) ?? "" }
                }
            }
            var packs: [String: String] = [:]
            for (slug, value) in (json["packs"] as? [String: Any]) ?? [:] {
                if let name = value as? String { packs[slug] = name }
            }
            var chips: [SearchEngine.ChipEntry] = []
            for item in (json["chips"] as? [[String: Any]]) ?? [] {
                guard let id = nonEmptyString(item["id"]) else { continue }
                let label = nonEmptyString(item["label"]) ?? id
                chips.append(SearchEngine.ChipEntry(id: id, label: label, q: nonEmptyString(item["q"])))
            }
            var from: [String: String] = [:]
            for (id, value) in (json["from"] as? [String: Any]) ?? [:] {
                if let code = value as? String { from[id] = code }
            }
            self.init(lang: lang, packs: packs, chips: chips, stickers: stickers, from: from)
        }
    }

    static func resolveURL(origin: String, raw: String?) -> String? {
        guard let trimmed = raw?.trimmingCharacters(in: .whitespacesAndNewlines), !trimmed.isEmpty else {
            return nil
        }
        let lower = trimmed.lowercased()
        if lower.hasPrefix("http://") || lower.hasPrefix("https://") {
            return trimmed
        }
        let base = trimTrailingSlashes(origin)
        let rel = trimmed.drop(while: { $0 == "/" })
        return "\(base)/\(rel)"
    }

    static func formatFromURL(_ url: String) -> String {
        let clean = url.split(separator: "?", maxSplits: 1).first
            .flatMap { $0.split(separator: "#", maxSplits: 1).first }
            .map(String.init) ?? url
        let fileName = clean.split(separator: "/").last.map(String.init) ?? clean
        if let dot = fileName.lastIndex(of: "."), dot < fileName.index(before: fileName.endIndex) {
            return String(fileName[fileName.index(after: dot)...]).lowercased()
        }
        return "webp"
    }

    static func packOfSticker(_ id: String) -> String {
        guard let range = id.range(of: #"-[0-9]+$"#, options: .regularExpression) else {
            return id
        }
        return String(id[..<range.lowerBound])
    }

    /// One file entry `{ f, w, h, bytes, preset }` → an absolute `AssetFile`, or `nil` when its code does not decode.
    static func fileOf(_ raw: Any?, owner: String, origin: String, preset fixedPreset: String? = nil, size: Int? = nil) -> AssetFile? {
        let dict = raw as? [String: Any]
        let ref = (raw as? String) ?? nonEmptyString(dict?["f"]) ?? nonEmptyString(dict?["url"])
        guard let url = KwayriMediaCode.mediaURL(ref, owner: owner, origin: origin) else { return nil }
        let preset = fixedPreset ?? nonEmptyString(dict?["preset"]) ?? "original"
        let fallback = size ?? (preset == "thumb" ? 180 : 360)
        return AssetFile(
            format: formatFromURL(url),
            w: intValue(dict?["w"]) ?? fallback,
            h: intValue(dict?["h"]) ?? fallback,
            bytes: int64Value(dict?["bytes"]),
            url: url,
            preset: preset
        )
    }

    /// 움직이는 파일 프리셋 — 기본 경로(opt-in 없음)에서는 Asset에 넣지 않는다(ASSET.md §1, §2 규칙 5–6).
    static let motionPresets: Set<String> = ["motion", "once", "sheet"]

    static func isMotionFile(_ f: AssetFile) -> Bool { motionPresets.contains(f.preset) }

    /// `KwayriMotion.include`일 때만 opt-in. 그 밖(nil 포함)은 정지 그림 기본값.
    static func wantsMotion(_ motion: String?) -> Bool { motion == KwayriMotion.include }

    /// 기본은 움직이는 파일을 뺀다. opt-in이면 `motionFile`(공식 움직임 `k-<id>`의 motion)을 preset "motion"으로 끝에 붙이고,
    /// 이미 움직이는 파일이 있으면(옛 팩 상세) 그대로 둔다. opt-in인데 파일이 없으면 원래 files를 그대로 둔다.
    static func applyMotion(_ files: [AssetFile], include: Bool, motionFile: AssetFile?) -> [AssetFile] {
        if !include && motionFile == nil { return files.filter { !isMotionFile($0) } }
        if let m = motionFile, !files.contains(where: isMotionFile) {
            return files + [AssetFile(format: m.format, w: m.w, h: m.h, bytes: m.bytes, url: m.url, preset: "motion", frames: m.frames, cols: m.cols, json: m.json)]
        }
        return files
    }

    /// A. A pack-detail sticker (ASSET.md §2): `detail` is that pack detail, `packRow` the base pack row.
    /// `motion`/`motionFile`: 움직임 opt-in(`KwayriMotion.include`)과 찾은 공식 움직임 파일.
    static func fromPackSticker(
        sticker: [String: Any],
        detail: [String: Any]?,
        packRow: [String: Any]?,
        lang: LangFile?,
        chain: [String] = [],
        origin: String,
        site: String,
        motion: String? = nil,
        motionFile: AssetFile? = nil
    ) -> Asset {
        let id = stringValue(sticker["id"]) ?? ""
        let raw = ((sticker["files"] as? [Any]) ?? []).compactMap { fileOf($0, owner: id, origin: origin) }
        let text = textFields(id: id, lang: lang, label: sticker["label"] as? [String: Any], chain: chain)
        let usageMap = sticker["usage"] as? [String: Any]
        // 움직임 opt-in: a:1 표시(새 팩 상세) 또는 옛 팩 상세에 남은 움직이는 파일이 있으면 받을 수 있다.
        let motionAvailable = (intValue(sticker["a"]) == 1) || raw.contains(where: isMotionFile)
        let files = applyMotion(raw, include: wantsMotion(motion), motionFile: motionFile)
        return buildAsset(
            id: id,
            lang: lang,
            text: text,
            usage: usageMap?[text.lang] as? String,
            animated: files.contains(where: { $0.preset == "motion" }),
            motionAvailable: motionAvailable,
            files: files,
            site: site,
            licenseURL: nonEmptyString(detail?["license"]),
            firstPublished: nonEmptyString(packRow?["publishedAt"]) ?? nonEmptyString(detail?["publishedAt"])
        )
    }

    /// B. A base row `{ id, t, a? }` (ASSET.md §2): only the thumbnail, `usage` is null.
    /// 움직임은 `motionAvailable`(a:1) 힌트로만 알린다. `motionFile`은 opt-in으로 공식 움직임을 찾았을 때만
    /// (팩 상세 없이 base로 대신할 때) 끝에 붙는다.
    static func fromBaseRow(
        row: [String: Any],
        packRow: [String: Any]?,
        lang: LangFile?,
        origin: String,
        site: String,
        motionFile: AssetFile? = nil
    ) -> Asset {
        let id = stringValue(row["id"]) ?? ""
        let thumbs = [fileOf(row["t"], owner: id, origin: origin, preset: "thumb", size: 180)].compactMap { $0 }
        let files = applyMotion(thumbs, include: false, motionFile: motionFile)
        let text = textFields(id: id, lang: lang)
        return buildAsset(
            id: id,
            lang: lang,
            text: text,
            usage: nil,
            animated: files.contains(where: { $0.preset == "motion" }),
            motionAvailable: intValue(row["a"]) == 1,
            files: files,
            site: site,
            licenseURL: nil,
            firstPublished: nonEmptyString(packRow?["publishedAt"])
        )
    }

    /// A base pack row → `CollectionSummary` (name from the language file, cover code owned by the slug).
    static func collectionSummary(packRow: [String: Any], lang: LangFile?, origin: String) -> CollectionSummary? {
        guard let slug = nonEmptyString(packRow["slug"]) else { return nil }
        return CollectionSummary(
            id: slug,
            name: nonEmptyString(lang?.packs[slug]) ?? slug,
            summary: nil,
            cover: KwayriMediaCode.mediaURL(stringValue(packRow["cover"]), owner: slug, origin: origin),
            count: intValue(packRow["count"]) ?? 0,
            animated: (packRow["animated"] as? Bool) ?? false,
            publishedAt: nonEmptyString(packRow["publishedAt"])
        )
    }

    public static func pickFile(
        asset: Asset,
        size: Double? = nil,
        scale: Double = 1.0,
        animate: Bool = true
    ) -> AssetFile? {
        guard !asset.files.isEmpty else { return nil }
        if animate, let motion = asset.files.first(where: { $0.preset == "motion" }) {
            return motion
        }
        // Display renditions only; platform presets (discord, telegram…) are for downloads (ASSET.md §4).
        let still = asset.files.filter { $0.preset == "original" || $0.preset == "thumb" }.sorted { $0.w < $1.w }
        if still.isEmpty { return asset.files.first(where: { $0.preset == "motion" }) }
        guard let size, size > 0 else {
            return still.first(where: { $0.preset == "original" }) ?? still.last
        }
        let effectiveScale = scale > 0 ? scale : 1.0
        let need = Int(ceil(size * effectiveScale))
        return still.first(where: { $0.w >= need }) ?? still.last
    }

    // MARK: - Helpers

    private struct TextFields {
        let lang: String
        let title: String
        let keywords: [String]
    }

    /// Title, keywords and language (ASSET.md §2 rule 2): the language file row `[title, ...keywords]`; without a
    /// row (drawing only), the pack detail's per-language `label` along `chain`; then the id.
    private static func textFields(id: String, lang: LangFile?, label: [String: Any]? = nil, chain: [String] = []) -> TextFields {
        let row = lang?.stickers[id]
        let words = (row.map { Array($0.dropFirst()) } ?? []).filter { !$0.isEmpty }
        let own = row == nil ? chain.first(where: { nonEmptyString(label?[$0]) != nil }) : nil
        let first = row?.first ?? ""
        let title = !first.isEmpty ? first : (words.first ?? own.flatMap { label?[$0] as? String } ?? id)
        let code: String
        if let lang, row != nil {
            code = nonEmptyString(lang.from[id]) ?? lang.lang
        } else {
            code = own ?? "ko"
        }
        return TextFields(lang: code, title: title, keywords: words)
    }

    private static func buildAsset(
        id: String,
        lang: LangFile?,
        text: TextFields,
        usage: String?,
        animated: Bool,
        motionAvailable: Bool,
        files: [AssetFile],
        site: String,
        licenseURL: String?,
        firstPublished: String?
    ) -> Asset {
        let siteBase = trimTrailingSlashes(site)
        let slug = packOfSticker(id)
        let page = "\(siteBase)/s/\(id)"
        let embed = "\(siteBase)/embed/stickers/\(id)"
        let oembed = "\(siteBase)/oembed?url=\(LocaleChain.encodeURIComponent(page))"
        return Asset(
            id: id,
            kind: "sticker",
            collection: CollectionRef(id: slug, name: nonEmptyString(lang?.packs[slug]) ?? slug),
            title: text.title,
            keywords: text.keywords,
            usage: usage,
            lang: text.lang,
            animated: animated,
            files: files,
            attribution: .default,
            license: License(code: "kwayri-stickers", url: licenseURL ?? "\(siteBase)/license"),
            credentials: Credentials(c2pa: true, firstPublished: firstPublished),
            links: AssetLinks(page: page, embed: embed, oembed: oembed),
            variant: nil,
            motionAvailable: motionAvailable
        )
    }

    static func trimTrailingSlashes(_ s: String) -> String {
        var end = s.endIndex
        while end > s.startIndex && s[s.index(before: end)] == "/" {
            end = s.index(before: end)
        }
        return String(s[..<end])
    }

    static func stringValue(_ any: Any?) -> String? {
        any as? String
    }

    static func nonEmptyString(_ any: Any?) -> String? {
        guard let s = any as? String else { return nil }
        let trimmed = s.trimmingCharacters(in: .whitespacesAndNewlines)
        return trimmed.isEmpty ? nil : s
    }

    static func intValue(_ any: Any?) -> Int? {
        if let n = any as? Int { return n }
        if let n = any as? NSNumber { return n.intValue }
        return nil
    }

    static func int64Value(_ any: Any?) -> Int64? {
        if any == nil || any is NSNull { return nil }
        if let n = any as? Int64 { return n }
        if let n = any as? Int { return Int64(n) }
        if let n = any as? NSNumber { return n.int64Value }
        return nil
    }

    static func stringArray(_ any: Any?) -> [String] {
        guard let arr = any as? [Any] else { return [] }
        return arr.compactMap { ($0 as? String).flatMap { $0.isEmpty ? nil : $0 } }
    }
}
