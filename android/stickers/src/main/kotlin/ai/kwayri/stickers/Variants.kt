package ai.kwayri.stickers

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.floor
import kotlin.math.min

/**
 * Variant parsing, ranking, selection, playback file resolution, and credit helpers
 * matching ASSET.md §6, CACHE.md §10, and the JS reference (`js/src/variants.js`).
 */
object KwayriVariants {
    /**
     * Best order (ASSET.md §6):
     * score7d descending -> publishedAt ascending (null as 0) -> id lexicographical ascending.
     */
    val bestOrder: Comparator<Variant> = Comparator { a, b ->
        val scoreCmp = b.score7d.compareTo(a.score7d)
        if (scoreCmp != 0) return@Comparator scoreCmp
        val pubA = a.publishedAt ?: 0L
        val pubB = b.publishedAt ?: 0L
        val pubCmp = pubA.compareTo(pubB)
        if (pubCmp != 0) return@Comparator pubCmp
        a.id.compareTo(b.id)
    }

    /**
     * Parses a public variant object (static manifest, CACHE.md §10) into a Variant with absolute file URLs.
     * File refs are media codes (`f`) owned by the variant's stickerId; a ref that does not decode is dropped.
     */
    fun toVariant(raw: JSONObject, stickerId: String, origin: String): Variant {
        val filesObj = raw.optJSONObject("files")
        val creatorObj = raw.optJSONObject("creator")
        val creatorId = raw.optString("creatorId", "").ifBlank {
            raw.optString("creator_id", "").ifBlank {
                creatorObj?.optString("id", "") ?: ""
            }
        }
        val handle = if (creatorObj == null || creatorObj.isNull("handle")) {
            null
        } else {
            creatorObj.optString("handle", "").takeIf { it.isNotBlank() }
        }
        val name = if (creatorObj == null || creatorObj.isNull("name")) {
            null
        } else {
            creatorObj.optString("name", "").takeIf { it.isNotBlank() }
        }
        val official = creatorObj?.optBoolean("official", false) ?: false

        val frameCount = if (raw.has("frameCount") && !raw.isNull("frameCount")) {
            raw.optInt("frameCount")
        } else {
            null
        }
        val fps = if (raw.has("fps") && !raw.isNull("fps")) {
            val v = raw.optDouble("fps", Double.NaN)
            if (v.isNaN()) null else v
        } else {
            null
        }
        val hasPositiveFps = fps != null && fps != 0.0
        val frameDurationsMs = if (hasPositiveFps) {
            null
        } else {
            parseIntList(raw.optJSONArray("frameDurationsMs"))
        }
        val durationMs = if (raw.has("durationMs") && !raw.isNull("durationMs")) {
            raw.optInt("durationMs")
        } else {
            null
        }
        val score7d = if (raw.has("score7d") && !raw.isNull("score7d")) {
            val s = raw.optDouble("score7d", 0.0)
            if (s.isNaN()) 0.0 else s
        } else {
            0.0
        }
        val publishedAt = parsePublishedAt(raw.opt("publishedAt"))

        val resolvedStickerId = raw.optString("stickerId", "").ifBlank {
            raw.optString("sticker_id", "").ifBlank { stickerId }
        }

        return Variant(
            id = raw.optString("id", ""),
            stickerId = resolvedStickerId,
            creatorId = creatorId,
            creator = VariantCreator(id = creatorId, handle = handle, name = name, official = official),
            frameCount = frameCount,
            fps = fps,
            frameDurationsMs = frameDurationsMs,
            durationMs = durationMs,
            score7d = score7d,
            publishedAt = publishedAt,
            files = VariantFiles(
                motion = parseVariantFile(filesObj?.optJSONObject("motion"), "motion", resolvedStickerId, origin),
                once = parseVariantFile(filesObj?.optJSONObject("once"), "once", resolvedStickerId, origin),
                sheet = parseVariantFile(filesObj?.optJSONObject("sheet"), "sheet", resolvedStickerId, origin),
                poster = parseVariantFile(filesObj?.optJSONObject("poster"), "poster", resolvedStickerId, origin)
            )
        )
    }

    /**
     * Picks a variantId from an already-filtered, best-ordered list of variants (ASSET.md §6.1).
     *
     * @param variants Published, non-withdrawn variants in best order.
     * @param animate `"off"` (or null) -> null; `"best"` -> first variant; `"random"` -> uniform
     *   choice excluding [previousVariantId] when 2+ variants exist; otherwise an exact variantId.
     * @param previousVariantId Previously sent variantId to avoid repeating on `"random"`.
     * @param by Optional creatorId filter.
     * @param random Optional RNG returning values in `[0.0, 1.0)` for deterministic testing.
     */
    fun chooseVariant(
        variants: List<Variant>,
        animate: String? = KwayriAnimate.BEST,
        previousVariantId: String? = null,
        by: String? = null,
        random: () -> Double = { Math.random() }
    ): String? {
        if (animate == null || animate == KwayriAnimate.OFF) return null
        val pool = if (!by.isNullOrEmpty()) variants.filter { it.creatorId == by } else variants
        if (animate == KwayriAnimate.BEST) return pool.firstOrNull()?.id
        if (animate == KwayriAnimate.RANDOM) {
            if (pool.isEmpty()) return null
            val choices = if (pool.size > 1 && previousVariantId != null) {
                val filtered = pool.filter { it.id != previousVariantId }
                if (filtered.isNotEmpty()) filtered else pool
            } else {
                pool
            }
            val r = random().coerceIn(0.0, 0.999999999999)
            val idx = min(choices.size - 1, floor(r * choices.size).toInt().coerceAtLeast(0))
            return choices[idx].id
        }
        return if (pool.any { it.id == animate }) animate else null
    }

    fun chooseVariant(
        variants: List<Variant>,
        animate: Boolean,
        previousVariantId: String? = null,
        by: String? = null,
        random: () -> Double = { Math.random() }
    ): String? = chooseVariant(
        variants = variants,
        animate = if (animate) KwayriAnimate.BEST else KwayriAnimate.OFF,
        previousVariantId = previousVariantId,
        by = by,
        random = random
    )

    /**
     * Returns the media file to play for a variant: `files.once` for `repeat == "1"` when
     * available, otherwise `files.motion`.
     */
    fun playFile(variant: Variant?, repeat: String = KwayriRepeat.LOOP): AssetFile? {
        if (variant == null) return null
        if (repeat == KwayriRepeat.ONCE && variant.files.once != null) {
            return variant.files.once
        }
        return variant.files.motion
    }

    /** True when [variant] is an official Kwayri animation rather than a community contribution. */
    fun isOfficial(variant: Variant): Boolean =
        variant.creatorId == "kwayri" || variant.creator.official

    /**
     * Returns a copy of [asset] carrying [variant] and the animation credit line (ASSET.md §6.4):
     * - Official (`creatorId == "kwayri"` or `creator.official`): `AI sticker by Kwayri` only (no "Animation by").
     * - Contributor with handle: `AI sticker by Kwayri · Animation by @handle` (links to `<site>/@handle`).
     * - Anonymous contributor (no handle): `AI sticker by Kwayri · Animation by a Kwayri animator` (links to `<site>`).
     */
    fun withVariant(
        asset: Asset,
        variant: Variant?,
        site: String = KwayriConfig.DEFAULT_ORIGIN
    ): Asset {
        if (variant == null) return asset.copy(variant = null)
        if (isOfficial(variant)) {
            return asset.copy(
                variant = variant,
                attribution = Attribution.DEFAULT
            )
        }
        val siteBase = site.trimEnd('/')
        val handle = variant.creator.handle?.trim()?.takeIf { it.isNotEmpty() }
        val who = if (handle != null) "@$handle" else "a Kwayri animator"
        val page = if (handle != null) "$siteBase/@$handle" else siteBase
        return asset.copy(
            variant = variant,
            attribution = Attribution(
                text = "${Attribution.DEFAULT_TEXT} · Animation by $who",
                url = Attribution.DEFAULT_URL,
                html = "${Attribution.DEFAULT_HTML} · <a href=\"$page\">Animation by $who</a>"
            )
        )
    }

    internal fun creatorDisplayName(variant: Variant): String? {
        if (isOfficial(variant)) return "Kwayri"
        val handle = variant.creator.handle?.trim()?.takeIf { it.isNotEmpty() }
        return handle?.let { "@$it" }
    }

    internal fun normalizeAnimate(animate: String?): String {
        val trimmed = animate?.trim()
        return if (trimmed.isNullOrEmpty()) KwayriAnimate.OFF else trimmed
    }

    internal fun isAnimateOff(animate: String?): Boolean {
        val norm = normalizeAnimate(animate)
        return norm == KwayriAnimate.OFF
    }

    private fun parseVariantFile(ref: JSONObject?, preset: String, owner: String, origin: String): AssetFile? {
        if (ref == null) return null
        val url = MediaCode.mediaUrl(ref.optStringOrNull("f"), owner, origin) ?: return null
        val format = ToAsset.formatFromUrl(url)
        val w = if (ref.has("w") && !ref.isNull("w")) ref.optInt("w", 360) else 360
        val h = if (ref.has("h") && !ref.isNull("h")) ref.optInt("h", 360) else 360
        val bytes = if (ref.has("bytes") && !ref.isNull("bytes")) ref.optLong("bytes") else null
        val frames = if (preset == "sheet" && ref.has("frames") && !ref.isNull("frames")) ref.optInt("frames") else null
        val cols = if (preset == "sheet" && ref.has("cols") && !ref.isNull("cols")) ref.optInt("cols") else null
        val json = if (preset == "sheet") MediaCode.mediaUrl(ref.optStringOrNull("json"), owner, origin) else null
        return AssetFile(
            format = format,
            w = w,
            h = h,
            bytes = bytes,
            url = url,
            preset = preset,
            frames = frames,
            cols = cols,
            json = json
        )
    }

    private fun parseIntList(arr: JSONArray?): List<Int>? {
        if (arr == null) return null
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) {
            out.add(arr.optInt(i))
        }
        return out
    }

    private fun parsePublishedAt(raw: Any?): Long? {
        if (raw == null || raw === JSONObject.NULL) return null
        return when (raw) {
            is Number -> raw.toLong()
            is String -> parseIso8601ToEpochMs(raw)
            else -> null
        }
    }

    private fun parseIso8601ToEpochMs(iso: String): Long? {
        val trimmed = iso.trim()
        if (trimmed.isEmpty()) return null
        val patterns = arrayOf(
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'",
            "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
            "yyyy-MM-dd'T'HH:mm:ssXXX"
        )
        for (p in patterns) {
            try {
                val sdf = SimpleDateFormat(p, Locale.ROOT).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                val date = sdf.parse(trimmed)
                if (date != null) return date.time
            } catch (_: Throwable) {
            }
        }
        return null
    }
}

/**
 * Top-level helper to pick the animation variant to send with a message (ASSET.md §6.1).
 *
 * Call this once when sending a sticker (`animate = "best"` or `"random"`), and **store the
 * returned `variantId` in the message payload** (or `null` for the still image). When rendering
 * the received message, pass `animate = message.variantId ?: "off"` so every participant sees
 * the exact same animation even if popularity rankings change later.
 *
 * Never throws; returns `null` if offline or if no matching published variant exists.
 */
suspend fun resolveVariant(
    context: Context,
    id: String,
    animate: String? = KwayriAnimate.BEST,
    previousVariantId: String? = null,
    by: String? = null,
    client: KwayriClient? = null,
    random: () -> Double = { Math.random() }
): String? {
    val active = client ?: Kwayri.defaultClient(context)
    return active.resolveVariant(
        id = id,
        animate = animate,
        previousVariantId = previousVariantId,
        by = by,
        random = random
    )
}

fun chooseVariant(
    variants: List<Variant>,
    animate: String? = KwayriAnimate.BEST,
    previousVariantId: String? = null,
    by: String? = null,
    random: () -> Double = { Math.random() }
): String? = KwayriVariants.chooseVariant(variants, animate, previousVariantId, by, random)

fun playFile(variant: Variant?, repeat: String = KwayriRepeat.LOOP): AssetFile? =
    KwayriVariants.playFile(variant, repeat)

fun withVariant(asset: Asset, variant: Variant?, site: String = KwayriConfig.DEFAULT_ORIGIN): Asset =
    KwayriVariants.withVariant(asset, variant, site)
