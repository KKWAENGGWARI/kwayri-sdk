import Foundation

/// Opaque media codes (docs/DELIVERY.md §2, CACHE.md §2.5).
///
/// Public catalog data carries a short code bound to its owner id (sticker id, or pack slug for covers and ZIPs)
/// instead of an address. `decodeMedia` turns it into a `media/…` path relative to the data origin, bit-for-bit the
/// same as the JS reference (`js/src/media-code.js`). Anything that does not fit returns `nil` — it never throws.
public enum KwayriMediaCode {
    private static let alphabet: [UInt8] = Array("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_".utf8)
    private static let alphabetIndex: [Int] = {
        var table = [Int](repeating: -1, count: 128)
        for (i, ch) in alphabet.enumerated() { table[Int(ch)] = i }
        return table
    }()
    private static let extensions: [Int: String] = [1: "webp", 2: "png", 3: "gif", 4: "json", 5: "zip"]

    /// `code` + its owner id → `media/…` path, or `nil` when it does not decode.
    public static func decodeMedia(_ code: String?, owner: String?) -> String? {
        guard let code, let owner else { return nil }
        let o = Array(owner.utf8)
        let c = Array(code.utf8)
        // Owner: ASCII [a-z0-9_-]{1,100}. Code: ASCII [A-Za-z0-9_-]{8,64}.
        guard (1...100).contains(o.count), o.allSatisfy(isOwnerByte) else { return nil }
        guard (8...64).contains(c.count) else { return nil }
        var indices: [Int] = []
        indices.reserveCapacity(c.count)
        for ch in c {
            guard ch < 128 else { return nil }
            let idx = alphabetIndex[Int(ch)]
            guard idx >= 0 else { return nil }
            indices.append(idx)
        }

        // Mask seed: FNV-1a 32 over "kw1:" + owner.
        var s: UInt32 = 0x811c_9dc5
        for byte in Array("kw1:".utf8) + o {
            s = (s ^ UInt32(byte)) &* 0x0100_0193
        }

        var b: [UInt8] = []
        b.reserveCapacity(c.count)
        var acc = 0
        var bits = 0
        for idx in indices {
            acc = ((acc << 6) | idx) & 0x3fff
            bits += 6
            if bits >= 8 {
                bits -= 8
                s ^= s &<< 13
                s ^= s &>> 17
                s ^= s &<< 5
                b.append(UInt8(truncatingIfNeeded: (acc >> bits) ^ Int(s & 0xff)))
            }
        }

        let n = b.count
        guard n >= 2 else { return nil }
        var check: UInt8 = 0x5a
        for i in 0..<(n - 1) {
            check = ((check &<< 1) | (check &>> 7)) ^ b[i]
        }
        guard check == b[n - 1], b[0] >> 5 == 1 else { return nil }

        let kind = Int(b[0] & 31)
        let ownerString = owner
        let pack = ToAsset.packOfSticker(ownerString)
        if n == 6 && kind < 3 {
            let suffix = ["", ".s", ".m"][kind]
            return "media/\(pack)/kwayri-\(ownerString)\(suffix).\(hex(b, 1, 4)).webp"
        }
        if n == 6 && kind == 3 {
            return "media/\(ownerString)/kwayri-\(ownerString)-cover.\(hex(b, 1, 4)).webp"
        }
        if n == 6 && kind == 5 {
            return "media/\(ownerString)/kwayri-\(ownerString)-stickers.\(hex(b, 1, 4)).zip"
        }
        if n == 9 && kind == 4, let ext = extensions[Int(b[3])] {
            let size = (Int(b[1]) << 8) | Int(b[2])
            return "media/\(pack)/presets/kwayri-\(ownerString).p\(size).\(hex(b, 4, 4)).\(ext)"
        }
        if n == 35 && kind == 6, let ext = extensions[Int(b[1])] {
            return "media/variants/\(hex(b, 2, 32)).\(ext)"
        }
        return nil
    }

    /// An absolute address for a code (or a legacy relative/absolute path) under `origin`; `nil` when it does not decode.
    static func mediaURL(_ ref: String?, owner: String?, origin: String) -> String? {
        guard let ref, !ref.isEmpty else { return nil }
        let lower = ref.lowercased()
        if lower.hasPrefix("http://") || lower.hasPrefix("https://") { return ref }
        let path: String?
        if ref.contains("/") {
            path = String(ref.drop(while: { $0 == "/" }))
        } else {
            path = decodeMedia(ref, owner: owner)
        }
        guard let path else { return nil }
        return "\(ToAsset.trimTrailingSlashes(origin))/\(path)"
    }

    private static func isOwnerByte(_ ch: UInt8) -> Bool {
        (ch >= 0x61 && ch <= 0x7a) || (ch >= 0x30 && ch <= 0x39) || ch == 0x5f || ch == 0x2d
    }

    private static func hex(_ b: [UInt8], _ from: Int, _ count: Int) -> String {
        let digits = Array("0123456789abcdef".utf8)
        var out = [UInt8]()
        out.reserveCapacity(count * 2)
        for byte in b[from..<(from + count)] {
            out.append(digits[Int(byte >> 4)])
            out.append(digits[Int(byte & 0x0f)])
        }
        return String(decoding: out, as: UTF8.self)
    }
}

/// `code` + owner id → `media/…` path (CACHE.md §2.5). Never throws; `nil` when the code does not decode.
public func decodeMedia(_ code: String, owner: String) -> String? {
    KwayriMediaCode.decodeMedia(code, owner: owner)
}
