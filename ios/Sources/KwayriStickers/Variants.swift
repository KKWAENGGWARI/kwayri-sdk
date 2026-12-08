import Foundation

/// Variant parsing, ranking, selection, playback file resolution, and credit helpers
/// matching ASSET.md §6, CACHE.md §10, and the JS reference (`js/src/variants.js`).
public enum KwayriVariants {
    /// Best order (ASSET.md §6):
    /// `score7d` descending -> `publishedAt` ascending (nil as 0) -> `id` lexicographical ascending.
    public static func isBestOrderBefore(_ a: Variant, _ b: Variant) -> Bool {
        if a.score7d != b.score7d {
            return a.score7d > b.score7d
        }
        let pubA = a.publishedAt ?? 0
        let pubB = b.publishedAt ?? 0
        if pubA != pubB {
            return pubA < pubB
        }
        return a.id < b.id
    }

    public static func sortBestOrder(_ variants: [Variant]) -> [Variant] {
        variants.sorted(by: isBestOrderBefore)
    }

    /// Parses a raw variant dictionary from a static manifest (file codes `f`, CACHE.md §10) into a `Variant`
    /// with absolute file URLs. Files whose code does not decode are left out.
    public static func toVariant(raw: [String: Any], stickerId: String, origin: String) -> Variant {
        let filesDict = raw["files"] as? [String: Any]
        let creatorDict = raw["creator"] as? [String: Any]
        let creatorId = ToAsset.nonEmptyString(raw["creatorId"])
            ?? ToAsset.nonEmptyString(raw["creator_id"])
            ?? ToAsset.nonEmptyString(creatorDict?["id"])
            ?? ""
        let handle = ToAsset.nonEmptyString(creatorDict?["handle"])
        let name = ToAsset.nonEmptyString(creatorDict?["name"])
        let official = (creatorDict?["official"] as? Bool) ?? false

        let frameCount = ToAsset.intValue(raw["frameCount"])
        let fps = doubleValue(raw["fps"])
        let hasPositiveFps = (fps ?? 0) != 0
        let frameDurationsMs: [Int]? = hasPositiveFps ? nil : intArray(raw["frameDurationsMs"])
        let durationMs = ToAsset.intValue(raw["durationMs"])
        let score7d = doubleValue(raw["score7d"]) ?? 0
        let publishedAt = parsePublishedAt(raw["publishedAt"])

        let resolvedStickerId = ToAsset.nonEmptyString(raw["stickerId"])
            ?? ToAsset.nonEmptyString(raw["sticker_id"])
            ?? stickerId
        let id = ToAsset.stringValue(raw["id"]) ?? ""

        return Variant(
            id: id,
            stickerId: resolvedStickerId,
            creatorId: creatorId,
            creator: VariantCreator(id: creatorId, handle: handle, name: name, official: official),
            frameCount: frameCount,
            fps: fps,
            frameDurationsMs: frameDurationsMs,
            durationMs: durationMs,
            score7d: score7d,
            publishedAt: publishedAt,
            files: VariantFiles(
                motion: parseVariantFile(filesDict?["motion"] as? [String: Any], preset: "motion", origin: origin, owner: resolvedStickerId),
                once: parseVariantFile(filesDict?["once"] as? [String: Any], preset: "once", origin: origin, owner: resolvedStickerId),
                sheet: parseVariantFile(filesDict?["sheet"] as? [String: Any], preset: "sheet", origin: origin, owner: resolvedStickerId),
                poster: parseVariantFile(filesDict?["poster"] as? [String: Any], preset: "poster", origin: origin, owner: resolvedStickerId)
            )
        )
    }

    /// Picks a `variantId` from an already-filtered, best-ordered list of variants (ASSET.md §6.1).
    public static func chooseVariant(
        _ variants: [Variant],
        animate: KwayriAnimate = .best,
        previousVariantId: String? = nil,
        by: String? = nil,
        random: (() -> Double)? = nil
    ) -> String? {
        let pool: [Variant]
        if let by, !by.isEmpty {
            pool = variants.filter { $0.creatorId == by }
        } else {
            pool = variants
        }
        switch animate {
        case .off:
            return nil
        case .best:
            return pool.first?.id
        case .random:
            guard !pool.isEmpty else { return nil }
            let choices: [Variant]
            if pool.count > 1, let prev = previousVariantId {
                let filtered = pool.filter { $0.id != prev }
                choices = filtered.isEmpty ? pool : filtered
            } else {
                choices = pool
            }
            let rRaw = random?() ?? Double.random(in: 0..<1)
            let r = min(max(rRaw, 0.0), 0.999999999999)
            let idx = min(choices.count - 1, max(0, Int(floor(r * Double(choices.count)))))
            return choices[idx].id
        case .variant(let targetId):
            return pool.contains(where: { $0.id == targetId }) ? targetId : nil
        }
    }

    public static func chooseVariant(
        _ variants: [Variant],
        animate: String,
        previousVariantId: String? = nil,
        by: String? = nil,
        random: (() -> Double)? = nil
    ) -> String? {
        chooseVariant(
            variants,
            animate: KwayriAnimate(animate),
            previousVariantId: previousVariantId,
            by: by,
            random: random
        )
    }

    /// Returns the file to play for a variant: `files.once` when `repeat == .once` and available,
    /// otherwise `files.motion`.
    public static func playFile(_ variant: Variant?, repeat repeatMode: KwayriRepeat = .loop) -> AssetFile? {
        guard let variant else { return nil }
        if repeatMode.isOnce, let once = variant.files.once {
            return once
        }
        return variant.files.motion
    }

    /// True when `variant` is an official Kwayri animation rather than a community contribution.
    public static func isOfficial(_ variant: Variant) -> Bool {
        variant.creatorId == "kwayri" || variant.creator.official
    }

    /// Returns a copy of `asset` carrying `variant` and the animation credit line (ASSET.md §6.4):
    /// - Official (`creatorId == "kwayri"` or `creator.official`): `AI sticker by Kwayri` only.
    /// - Contributor with handle: `AI sticker by Kwayri · Animation by @handle` (`<site>/@handle`).
    /// - Anonymous contributor (no handle): `AI sticker by Kwayri · Animation by a Kwayri animator` (`<site>`).
    public static func withVariant(
        _ asset: Asset,
        _ variant: Variant?,
        site: String = KwayriConfig.defaultOrigin
    ) -> Asset {
        guard let variant else {
            return Asset(
                id: asset.id,
                kind: asset.kind,
                collection: asset.collection,
                title: asset.title,
                keywords: asset.keywords,
                usage: asset.usage,
                lang: asset.lang,
                animated: asset.animated,
                files: asset.files,
                attribution: asset.attribution,
                license: asset.license,
                credentials: asset.credentials,
                links: asset.links,
                variant: nil,
                motionAvailable: asset.motionAvailable
            )
        }
        let attribution: Attribution
        if isOfficial(variant) {
            attribution = .default
        } else {
            let siteBase = ToAsset.trimTrailingSlashes(site)
            let handle = variant.creator.handle?.trimmingCharacters(in: .whitespacesAndNewlines)
            let validHandle = (handle?.isEmpty == false) ? handle : nil
            let who = validHandle.map { "@\($0)" } ?? "a Kwayri animator"
            let page = validHandle.map { "\(siteBase)/@\($0)" } ?? siteBase
            attribution = Attribution(
                text: "\(Attribution.defaultText) · Animation by \(who)",
                url: Attribution.defaultURL,
                html: "\(Attribution.defaultHTML) · <a href=\"\(page)\">Animation by \(who)</a>"
            )
        }
        return Asset(
            id: asset.id,
            kind: asset.kind,
            collection: asset.collection,
            title: asset.title,
            keywords: asset.keywords,
            usage: asset.usage,
            lang: asset.lang,
            animated: asset.animated,
            files: asset.files,
            attribution: attribution,
            license: asset.license,
            credentials: asset.credentials,
            links: asset.links,
            variant: variant,
            motionAvailable: asset.motionAvailable
        )
    }

    static func creatorDisplayName(_ variant: Variant) -> String? {
        if isOfficial(variant) {
            return "Kwayri"
        }
        if let h = variant.creator.handle?.trimmingCharacters(in: .whitespacesAndNewlines), !h.isEmpty {
            return "@\(h)"
        }
        return nil
    }

    private static func parseVariantFile(
        _ ref: [String: Any]?,
        preset: String,
        origin: String,
        owner: String
    ) -> AssetFile? {
        // Public manifests carry codes (`f`, owner = the variant's stickerId); a few API answers still carry `url`.
        guard let ref,
              let url = KwayriMediaCode.mediaURL(
                ToAsset.nonEmptyString(ref["f"]) ?? ToAsset.nonEmptyString(ref["url"]),
                owner: owner,
                origin: origin
              ) else {
            return nil
        }
        let format = ToAsset.formatFromURL(url)
        let w = ToAsset.intValue(ref["w"]) ?? 360
        let h = ToAsset.intValue(ref["h"]) ?? 360
        let bytes = ToAsset.int64Value(ref["bytes"])
        let frames = (preset == "sheet") ? ToAsset.intValue(ref["frames"]) : nil
        let cols = (preset == "sheet") ? ToAsset.intValue(ref["cols"]) : nil
        let json = (preset == "sheet")
            ? KwayriMediaCode.mediaURL(ToAsset.nonEmptyString(ref["json"]) ?? ToAsset.nonEmptyString(ref["jsonUrl"]), owner: owner, origin: origin)
            : nil
        return AssetFile(
            format: format,
            w: w,
            h: h,
            bytes: bytes,
            url: url,
            preset: preset,
            frames: frames,
            cols: cols,
            json: json
        )
    }

    private static func doubleValue(_ any: Any?) -> Double? {
        if any == nil || any is NSNull { return nil }
        if let d = any as? Double { return d }
        if let i = any as? Int { return Double(i) }
        if let n = any as? NSNumber { return n.doubleValue }
        return nil
    }

    private static func intArray(_ any: Any?) -> [Int]? {
        guard let arr = any as? [Any] else { return nil }
        return arr.compactMap { ToAsset.intValue($0) }
    }

    private static func parsePublishedAt(_ any: Any?) -> Int64? {
        if let ms = ToAsset.int64Value(any) {
            return ms
        }
        if let iso = any as? String {
            let trimmed = iso.trimmingCharacters(in: .whitespacesAndNewlines)
            guard !trimmed.isEmpty else { return nil }
            let f1 = ISO8601DateFormatter()
            f1.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
            if let d = f1.date(from: trimmed) {
                return Int64((d.timeIntervalSince1970 * 1000.0).rounded())
            }
            let f2 = ISO8601DateFormatter()
            f2.formatOptions = [.withInternetDateTime]
            if let d = f2.date(from: trimmed) {
                return Int64((d.timeIntervalSince1970 * 1000.0).rounded())
            }
        }
        return nil
    }
}

/// Picks the animation variant to send with a message (ASSET.md §6.1).
///
/// Call this once when sending a sticker (`animate: .best` or `.random`), and **store the returned
/// `variantId` in the message** (`nil` = still picture). Recipients then draw with
/// `KwayriSticker(id: stickerId, animate: KwayriAnimate(message.variantId))` so everyone sees
/// the exact same motion even if the top-ranked variant changes later.
///
/// Never throws; returns `nil` when offline or when no matching published variant exists.
public func resolveVariant(
    _ id: String,
    animate: KwayriAnimate = .best,
    previousVariantId: String? = nil,
    by: String? = nil,
    client: KwayriClient? = nil,
    random: (() -> Double)? = nil
) async -> String? {
    let active = client ?? Kwayri.defaultClient
    return await active.resolveVariant(
        id,
        animate: animate,
        previousVariantId: previousVariantId,
        by: by,
        random: random
    )
}

public func chooseVariant(
    _ variants: [Variant],
    animate: KwayriAnimate = .best,
    previousVariantId: String? = nil,
    by: String? = nil,
    random: (() -> Double)? = nil
) -> String? {
    KwayriVariants.chooseVariant(variants, animate: animate, previousVariantId: previousVariantId, by: by, random: random)
}

public func playFile(_ variant: Variant?, repeat repeatMode: KwayriRepeat = .loop) -> AssetFile? {
    KwayriVariants.playFile(variant, repeat: repeatMode)
}

public func withVariant(_ asset: Asset, _ variant: Variant?, site: String = KwayriConfig.defaultOrigin) -> Asset {
    KwayriVariants.withVariant(asset, variant, site: site)
}
