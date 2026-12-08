package ai.kwayri.stickers

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Animatable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Zero-dependency Android View horizontal motion picker for one sticker (ASSET.md §6.3).
 *
 * - First cell: still sticker image (`variantId = null`, accessibility label = `still`)
 * - Following cells: published variants in best order playing live (`files.motion`),
 *   accessibility label = `animationBy` (`@handle` or `creatorId`)
 * - If 0 variants exist, displays only the still cell.
 * - Selected cell shows an accent border + top-right checkmark badge.
 */
class KwayriVariantPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : HorizontalScrollView(context, attrs, defStyleAttr) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val rowContainer = LinearLayout(context)
    private var unsubscribe: (() -> Unit)? = null
    private var loadGeneration = 0
    private var suppressSetters = false

    private data class CellItem(
        val variantId: String?,
        val url: String,
        val label: String,
        val animated: Boolean
    )

    private var items: List<CellItem> = emptyList()
    private val cellBoxes = ArrayList<Pair<String?, FrameLayout>>()
    private val animatableViews = ArrayList<ImageView>()

    var onSelect: ((VariantSelection) -> Unit)? = null

    var client: KwayriClient? = null
        set(value) {
            if (field !== value) {
                field = value
                if (!suppressSetters) {
                    resubscribe()
                    reload()
                }
            }
        }

    var stickerId: String? = null
        set(value) {
            if (field != value) {
                field = value
                if (!suppressSetters) reload()
            }
        }

    /** Currently selected variantId (`null` = still picture). */
    var value: String? = null
        set(v) {
            if (field != v) {
                field = v
                if (!suppressSetters) updateSelectionChrome()
            }
        }

    /** Optional creatorId filter. */
    var by: String? = null
        set(v) {
            if (field != v) {
                field = v
                if (!suppressSetters) reload()
            }
        }

    /** Optional UI language override for accessibility labels. */
    var lang: String? = null
        set(v) {
            if (field != v) {
                field = v
                if (!suppressSetters) reload()
            }
        }

    var cellSizeDp: Int = 64
        set(v) {
            val clamped = v.coerceAtLeast(36)
            if (field != clamped) {
                field = clamped
                renderRow()
            }
        }

    init {
        isHorizontalScrollBarEnabled = false
        clipToPadding = false
        rowContainer.orientation = LinearLayout.HORIZONTAL
        rowContainer.gravity = Gravity.CENTER_VERTICAL
        val pad = dp(4)
        rowContainer.setPadding(pad, pad, pad, pad)
        addView(rowContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    fun setSticker(
        id: String?,
        client: KwayriClient? = this.client,
        value: String? = this.value,
        by: String? = this.by,
        lang: String? = this.lang
    ) {
        val clientChanged = this.client !== client
        val needReload = this.stickerId != id || clientChanged || this.by != by || this.lang != lang
        suppressSetters = true
        this.client = client
        this.value = value
        this.by = by
        this.lang = lang
        this.stickerId = id
        suppressSetters = false
        if (clientChanged) resubscribe()
        if (needReload) reload() else updateSelectionChrome()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resubscribe()
        if (!stickerId.isNullOrBlank() && items.isEmpty()) {
            reload()
        } else {
            startCellAnimations()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        unsubscribe?.invoke()
        unsubscribe = null
        stopCellAnimations()
    }

    private fun activeClient(): KwayriClient = client ?: Kwayri.defaultClient(context)

    private fun resubscribe() {
        unsubscribe?.invoke()
        unsubscribe = null
        if (!isAttachedToWindow) return
        unsubscribe = activeClient().subscribe { change ->
            if (change == KwayriChange.UPDATE) {
                mainHandler.post { reload() }
            }
        }
    }

    fun reload() {
        val gen = ++loadGeneration
        val id = stickerId
        if (id.isNullOrBlank()) {
            items = emptyList()
            renderRow()
            return
        }
        val c = activeClient()
        val effectiveLang = lang ?: c.lang
        val strings = PickerStrings(context, effectiveLang)
        val density = resources.displayMetrics.density.toDouble().coerceAtLeast(1.0)
        val sizeLogical = cellSizeDp.toDouble()
        val byFilter = by

        c.executeAsync({
            val asset = try {
                c.getSync(id, includeKeywords = false)
            } catch (_: Throwable) {
                null
            } ?: return@executeAsync emptyList<CellItem>()
            val variants = try {
                c.variantsSync(asset.id, by = byFilter)
            } catch (_: Throwable) {
                emptyList()
            }
            val out = ArrayList<CellItem>(1 + variants.size)
            val still = ToAsset.pickFile(asset, size = sizeLogical, scale = density, animate = false)
            if (still != null) {
                out.add(
                    CellItem(
                        variantId = null,
                        url = still.url,
                        label = strings.still,
                        animated = false
                    )
                )
            }
            for (v in variants) {
                val motionUrl = v.files.motion?.url ?: continue
                out.add(
                    CellItem(
                        variantId = v.id,
                        url = motionUrl,
                        label = strings.variantLabel(v),
                        animated = true
                    )
                )
            }
            out
        }) { res ->
            mainHandler.post {
                if (gen != loadGeneration) return@post
                items = res.getOrDefault(emptyList())
                renderRow()
            }
        }
    }

    private fun renderRow() {
        stopCellAnimations()
        rowContainer.removeAllViews()
        cellBoxes.clear()
        animatableViews.clear()

        val c = activeClient()
        val cellPx = dp(cellSizeDp)
        val gapPx = dp(8)
        val innerPad = dp(4)
        val id = stickerId ?: return

        items.forEachIndexed { index, item ->
            val selected = value == item.variantId
            val cell = FrameLayout(context).apply {
                contentDescription = item.label
                isSelected = selected
                isClickable = true
                isFocusable = true
                background = cellBackground(selected)
                setPadding(innerPad, innerPad, innerPad, innerPad)
                layoutParams = LinearLayout.LayoutParams(cellPx, cellPx).apply {
                    if (index > 0) marginStart = gapPx
                }
            }

            val img = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            cell.addView(img, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            if (item.animated) {
                animatableViews.add(img)
            }

            val badge = TextView(context).apply {
                tag = TAG_CHECK_BADGE
                text = "✓"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(COLOR_ACCENT)
                }
                visibility = if (selected) VISIBLE else GONE
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val badgeSize = dp(16)
            cell.addView(
                badge,
                FrameLayout.LayoutParams(badgeSize, badgeSize, Gravity.TOP or Gravity.END)
            )

            cell.setOnClickListener {
                value = item.variantId
                c.signal(
                    type = if (item.variantId != null) TelemetrySignalType.VARIANT_PICK else TelemetrySignalType.PICK,
                    data = TelemetrySignalData(
                        stickerId = id,
                        variantId = item.variantId,
                        packId = ToAsset.packOfSticker(id),
                        lang = c.lang
                    )
                )
                onSelect?.invoke(VariantSelection(stickerId = id, variantId = item.variantId))
            }

            // Load image (cached or async)
            val cached = c.getCachedMediaSync(item.url, allowAnimation = item.animated)
            if (cached != null) {
                applyCellMedia(img, cached, item.animated)
            } else {
                val expectedGen = loadGeneration
                c.executeAsync({ c.loadMediaSync(item.url, allowAnimation = item.animated) }) { res ->
                    mainHandler.post {
                        if (expectedGen != loadGeneration) return@post
                        res.getOrNull()?.let { media ->
                            applyCellMedia(img, media, item.animated)
                        }
                    }
                }
            }

            rowContainer.addView(cell)
            cellBoxes.add(item.variantId to cell)
        }
    }

    private fun applyCellMedia(img: ImageView, media: DecodedStickerMedia, animated: Boolean) {
        (img.drawable as? Animatable)?.stop()
        val drawable = MediaDecoder.createDrawable(media, resources, repeatOnce = false)
        img.setImageDrawable(drawable)
        if (animated && isAttachedToWindow) {
            (drawable as? Animatable)?.start()
        }
    }

    private fun updateSelectionChrome() {
        for ((vid, cell) in cellBoxes) {
            val selected = value == vid
            cell.isSelected = selected
            cell.background = cellBackground(selected)
            cell.findViewWithTag<TextView>(TAG_CHECK_BADGE)?.visibility = if (selected) VISIBLE else GONE
        }
    }

    private fun startCellAnimations() {
        for (img in animatableViews) {
            val anim = img.drawable as? Animatable ?: continue
            if (!anim.isRunning) anim.start()
        }
    }

    private fun stopCellAnimations() {
        for (img in animatableViews) {
            val anim = img.drawable as? Animatable ?: continue
            if (anim.isRunning) anim.stop()
        }
    }

    private fun cellBackground(selected: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            setColor(COLOR_CELL_BG)
            cornerRadius = dp(14).toFloat()
            setStroke(dp(2), if (selected) COLOR_ACCENT else Color.TRANSPARENT)
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    companion object {
        private val COLOR_ACCENT = Color.parseColor("#3D4DF5")
        private val COLOR_CELL_BG = Color.parseColor("#F4F5F8")
        private const val TAG_CHECK_BADGE = "kwayri_variant_check"
    }
}
