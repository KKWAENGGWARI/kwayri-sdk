package ai.kwayri.stickers

/**
 * Opaque media codes (DELIVERY.md §2, CACHE.md §2.5): catalog data carries a short code bound to its owner id
 * (sticker id, or pack slug for covers and ZIPs) instead of an address. This turns it into a path under the origin.
 * Bit-for-bit the same as `js/src/media-code.js`; anything that does not fit gives null and never throws.
 */
object MediaCode {
    private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val EXT = arrayOf(null, "webp", "png", "gif", "json", "zip")
    private val OWNER = Regex("^[a-z0-9_-]{1,100}$")
    private val CODE = Regex("^[A-Za-z0-9_-]{8,64}$")
    private val TRAILING_NUMBER = Regex("-\\d+$")

    /** `media/…` path for [code] owned by [owner], or null when it does not decode. */
    fun decodeMedia(code: String?, owner: String?): String? {
        return try {
            decodeOrNull(code, owner)
        } catch (_: Throwable) {
            null
        }
    }

    private fun decodeOrNull(code: String?, owner: String?): String? {
        val o = owner ?: return null
        if (code == null || !OWNER.matches(o) || !CODE.matches(code)) return null
        // FNV-1a 32 over "kw1:" + owner (ASCII), then an xorshift32 mask per byte. Int arithmetic wraps like Math.imul.
        var s = 0x811c9dc5.toInt()
        for (ch in "kw1:$o") s = (s xor ch.code) * 0x01000193
        val out = ByteArray(code.length * 6 / 8)
        var n = 0
        var acc = 0
        var bits = 0
        for (ch in code) {
            acc = ((acc shl 6) or B64.indexOf(ch)) and 0x3fff
            bits += 6
            if (bits >= 8) {
                bits -= 8
                s = s xor (s shl 13)
                s = s xor (s ushr 17)
                s = s xor (s shl 5)
                out[n++] = (((acc shr bits) xor s) and 0xff).toByte()
            }
        }
        if (n < 2) return null
        val b = IntArray(n) { out[it].toInt() and 0xff }
        var c = 0x5a
        for (i in 0 until n - 1) c = (((c shl 1) or (c shr 7)) and 0xff) xor b[i]
        if (c != b[n - 1] || (b[0] shr 5) != 1) return null
        val k = b[0] and 31
        val pack = o.replace(TRAILING_NUMBER, "")
        if (n == 6 && k < 3) return "media/$pack/kwayri-$o${arrayOf("", ".s", ".m")[k]}.${hex(b, 1, 4)}.webp"
        if (n == 6 && k == 3) return "media/$o/kwayri-$o-cover.${hex(b, 1, 4)}.webp"
        if (n == 6 && k == 5) return "media/$o/kwayri-$o-stickers.${hex(b, 1, 4)}.zip"
        if (n == 9 && k == 4) {
            val ext = EXT.getOrNull(b[3]) ?: return null
            return "media/$pack/presets/kwayri-$o.p${(b[1] shl 8) or b[2]}.${hex(b, 4, 4)}.$ext"
        }
        if (n == 35 && k == 6) {
            val ext = EXT.getOrNull(b[1]) ?: return null
            return "media/variants/${hex(b, 2, 32)}.$ext"
        }
        return null
    }

    /** Absolute address for a code (or an already relative/absolute path) under [origin]; null when it does not decode. */
    fun mediaUrl(ref: String?, owner: String?, origin: String): String? {
        val r = ref?.trim()
        if (r.isNullOrEmpty()) return null
        if (r.startsWith("http://", ignoreCase = true) || r.startsWith("https://", ignoreCase = true)) return r
        val path = if (r.contains('/')) r.trimStart('/') else decodeMedia(r, owner) ?: return null
        return "${origin.trimEnd('/')}/$path"
    }

    private fun hex(b: IntArray, from: Int, count: Int): String {
        val sb = StringBuilder(count * 2)
        for (i in from until from + count) {
            sb.append(HEX[b[i] ushr 4]).append(HEX[b[i] and 0x0f])
        }
        return sb.toString()
    }

    private const val HEX = "0123456789abcdef"
}
