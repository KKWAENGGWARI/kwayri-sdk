package ai.kwayri.stickers

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * Zero-dependency Android View sticker picker.
 * - Search bar + clear button
 * - Emotion chips (All + localized chips)
 * - Recent tab (hidden when empty) + pack tabs
 * - 4-column virtualized sticker grid
 * - Offline / empty / error + retry states
 * - Fixed "AI sticker by Kwayri" attribution footer linking to https://kwayri.ai
 */
class KwayriPickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var unsubscribe: (() -> Unit)? = null
    private var subscribedClient: KwayriClient? = null
    private var searchDebounce: Runnable? = null
    private var loadGeneration = 0
    private var tabLoadGeneration = 0

    private data class PackTabEntry(
        val id: String,
        val coverUrl: String?,
        val box: FrameLayout,
        val imageView: ImageView,
        var loadedUrl: String? = null,
        var loadingUrl: String? = null
    )

    private sealed class TapResult {
        class Ok(val asset: Asset) : TapResult()
        object Withdrawn : TapResult()
    }

    private var recentTabButton: TextView? = null
    private val packTabEntries = ArrayList<PackTabEntry>()

    var onSelect: ((Asset) -> Unit)? = null

    var lang: String? = null
        set(value) {
            if (field != value) {
                field = value
                resubscribe()
                refreshLocalizedChrome()
                loadInitial()
            }
        }

    var emotionsFilter: List<String>? = null
        set(value) {
            if (field != value) {
                field = value
                renderChips()
            }
        }

    var client: KwayriClient? = null
        set(value) {
            if (field !== value) {
                field = value
                resubscribe()
                refreshLocalizedChrome()
                loadInitial()
            }
        }

    // State
    private var collections: List<CollectionSummary> = emptyList()
    private var emotions: List<EmotionChip> = emptyList()
    private var recentAssets: List<Asset> = emptyList()
    private var currentStickers: List<Asset> = emptyList()
    private var queryText: String = ""
    private var selectedEmotionId: String? = null
    private var selectedTab: String = TAB_FIRST_PACK // TAB_RECENT or pack slug
    private var isLoading: Boolean = false
    private var errorMessage: String? = null
    private var isOfflineBanner: Boolean = false

    // Views
    private val searchInput: EditText
    private val clearButton: TextView
    private val chipsContainer: LinearLayout
    private val tabsScroll: HorizontalScrollView
    private val tabsContainer: LinearLayout
    private val offlineBanner: TextView
    private val gridView: GridView
    private val loadingView: ProgressBar
    private val emptyStateBox: LinearLayout
    private val emptyTitleView: TextView
    private val emptyHintView: TextView
    private val errorStateBox: LinearLayout
    private val errorTextView: TextView
    private val retryButton: Button
    private val attributionView: TextView

    private val gridAdapter = StickerGridAdapter()

    init {
        orientation = VERTICAL
        setBackgroundColor(Color.WHITE)

        // 1. Search bar row
        val searchRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
        }
        val searchBox = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(Color.parseColor("#F3F4F6"), dp(12), Color.parseColor("#D1D5DB"), dp(1))
            setPadding(dp(12), 0, dp(4), 0)
        }
        searchInput = EditText(context).apply {
            background = null
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(Color.parseColor("#111827"))
            setHintTextColor(Color.parseColor("#6B7280"))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            minimumHeight = dp(44)
        }
        clearButton = TextView(context).apply {
            text = "×"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTextColor(Color.parseColor("#374151"))
            gravity = Gravity.CENTER
            minimumWidth = dp(44)
            minimumHeight = dp(44)
            visibility = GONE
            setOnClickListener {
                searchInput.setText("")
            }
        }
        searchBox.addView(searchInput, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(clearButton, LayoutParams(dp(44), dp(44)))
        searchRow.addView(searchBox, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(searchRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 2. Emotion chips strip
        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(4), dp(12), dp(6))
            clipToPadding = false
        }
        chipsContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        chipsScroll.addView(chipsContainer)
        addView(chipsScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 3. Offline notice (only when offline with recent stickers available)
        offlineBanner = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#1F2937"))
            setBackgroundColor(Color.parseColor("#F3F4F6"))
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = GONE
        }
        addView(offlineBanner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 4. Pack tabs (Recent + collections)
        tabsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(dp(12), dp(4), dp(12), dp(6))
            clipToPadding = false
            setOnScrollChangeListener { _, _, _, _, _ -> loadVisiblePackTabCovers() }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> loadVisiblePackTabCovers() }
        }
        tabsContainer = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabsScroll.addView(tabsContainer)
        addView(tabsScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 5. Main content container
        val contentFrame = FrameLayout(context)

        gridView = GridView(context).apply {
            numColumns = 4
            horizontalSpacing = dp(8)
            verticalSpacing = dp(8)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            clipToPadding = false
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            adapter = gridAdapter
        }
        contentFrame.addView(
            gridView,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        loadingView = ProgressBar(context).apply {
            visibility = GONE
        }
        contentFrame.addView(
            loadingView,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        )

        emptyStateBox = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = GONE
        }
        emptyTitleView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#111827"))
            gravity = Gravity.CENTER
        }
        emptyHintView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(Color.parseColor("#4B5563"))
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        emptyStateBox.addView(emptyTitleView)
        emptyStateBox.addView(emptyHintView)
        contentFrame.addView(
            emptyStateBox,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        errorStateBox = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(24), dp(24), dp(24))
            visibility = GONE
        }
        errorTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(Color.parseColor("#111827"))
            gravity = Gravity.CENTER
        }
        retryButton = Button(context).apply {
            isAllCaps = false
            minimumHeight = dp(44)
            setOnClickListener { loadInitial(forceRefresh = true) }
        }
        errorStateBox.addView(errorTextView)
        errorStateBox.addView(
            retryButton,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        )
        contentFrame.addView(
            errorStateBox,
            FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        addView(contentFrame, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 6. Fixed attribution footer (never translated per DESIGN.md & CACHE.md)
        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#E5E7EB"))
        }
        addView(divider, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))

        attributionView = TextView(context).apply {
            text = Attribution.DEFAULT_TEXT
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.parseColor("#4B5563"))
            gravity = Gravity.CENTER
            minimumHeight = dp(40)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setOnClickListener {
                try {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(Attribution.DEFAULT_URL)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                } catch (_: Throwable) {
                }
            }
        }
        addView(attributionView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // Search input watcher
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val next = s?.toString() ?: ""
                clearButton.visibility = if (next.isEmpty()) GONE else VISIBLE
                if (next != queryText) {
                    queryText = next
                    scheduleFilterReload()
                }
            }
        })

        refreshLocalizedChrome()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        resubscribe()
        if (collections.isEmpty() && recentAssets.isEmpty() && !isLoading) {
            loadInitial()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        searchDebounce?.let { mainHandler.removeCallbacks(it) }
        unsubscribe?.invoke()
        unsubscribe = null
        subscribedClient = null
    }

    private fun baseClient(): KwayriClient = client ?: Kwayri.defaultClient(context)

    private fun activeClient(): KwayriClient = baseClient().forLang(lang)

    private fun strings(): PickerStrings {
        val effectiveLang = lang ?: activeClient().lang
        return PickerStrings(context, effectiveLang)
    }

    private fun resubscribe() {
        unsubscribe?.invoke()
        unsubscribe = null
        subscribedClient = null
        if (!isAttachedToWindow) return
        val c = activeClient()
        subscribedClient = c
        unsubscribe = c.subscribe { change ->
            mainHandler.post {
                if (subscribedClient !== activeClient()) {
                    resubscribe()
                    refreshLocalizedChrome()
                    loadInitial()
                    return@post
                }
                when (change) {
                    KwayriChange.UPDATE -> reloadRecentAndView()
                    KwayriChange.RECENT -> reloadRecentOnly()
                }
            }
        }
    }

    private fun refreshLocalizedChrome() {
        val s = strings()
        searchInput.hint = s.searchPlaceholder
        searchInput.contentDescription = s.searchLabel
        clearButton.contentDescription = s.clear
        loadingView.contentDescription = s.loading
        emptyHintView.text = s.noResultsHint
        retryButton.text = s.retry
        offlineBanner.text = s.offline
        recentTabButton?.text = s.recent
    }

    fun reload() {
        loadInitial(forceRefresh = true)
    }

    private fun loadInitial(forceRefresh: Boolean = false) {
        val gen = ++loadGeneration
        val c = activeClient()
        isLoading = true
        errorMessage = null
        isOfflineBanner = false
        renderState()

        c.executeAsync({
            if (forceRefresh) {
                c.refreshSync()
            }
            val recent = try {
                c.recentStickersSync()
            } catch (_: Throwable) {
                emptyList()
            }
            val cols = c.collectionsSync()
            val emos = try {
                c.emotionsSync()
            } catch (_: Throwable) {
                emptyList()
            }
            Triple(recent, cols, emos)
        }) { res ->
            mainHandler.post {
                if (gen != loadGeneration) return@post
                isLoading = false
                res.fold(
                    onSuccess = { (recent, cols, emos) ->
                        recentAssets = recent
                        collections = cols
                        emotions = emos
                        errorMessage = null
                        isOfflineBanner = false

                        if (selectedTab == TAB_FIRST_PACK ||
                            (selectedTab == TAB_RECENT && recent.isEmpty()) ||
                            (selectedTab != TAB_RECENT && cols.none { it.id == selectedTab })
                        ) {
                            selectedTab = if (recent.isNotEmpty()) {
                                TAB_RECENT
                            } else {
                                cols.firstOrNull()?.id ?: TAB_FIRST_PACK
                            }
                        }
                        renderChips()
                        rebuildTabs()
                        loadCurrentGrid()
                    },
                    onFailure = {
                        c.executeAsync({ c.recentStickersSync() }) { recentRes ->
                            mainHandler.post {
                                if (gen != loadGeneration) return@post
                                val rec = recentRes.getOrDefault(emptyList())
                                recentAssets = rec
                                if (rec.isNotEmpty()) {
                                    isOfflineBanner = true
                                    errorMessage = null
                                    selectedTab = TAB_RECENT
                                    currentStickers = rec
                                    rebuildTabs()
                                    renderState()
                                } else {
                                    isOfflineBanner = false
                                    errorMessage = strings().loadError
                                    currentStickers = emptyList()
                                    renderState()
                                }
                            }
                        }
                    }
                )
            }
        }
    }

    /**
     * Only the recent list changed (S4 `RECENT`): update the recent data and recent tab without reloading packs,
     * emotion chips, or the active pack/search grid.
     */
    private fun reloadRecentOnly() {
        val c = activeClient()
        c.executeAsync({
            try {
                c.recentStickersSync()
            } catch (_: Throwable) {
                emptyList()
            }
        }) { res ->
            mainHandler.post {
                val recent = res.getOrNull() ?: return@post
                val hadRecent = recentAssets.isNotEmpty()
                recentAssets = recent
                val hasRecent = recentAssets.isNotEmpty()
                if (hadRecent != hasRecent) {
                    syncRecentTabVisibility()
                }
                val isFiltering = queryText.trim().isNotEmpty() || selectedEmotionId != null
                if (!isFiltering && selectedTab == TAB_RECENT) {
                    if (recentAssets.isEmpty()) {
                        selectedTab = collections.firstOrNull()?.id ?: TAB_FIRST_PACK
                        updateTabSelection()
                        loadCurrentGrid()
                    } else {
                        currentStickers = recentAssets
                        renderState()
                    }
                }
            }
        }
    }

    /**
     * The client changed (new catalog, another language file, or a withdrawal): refresh chips,
     * pack names, tabs and the visible grid in place — the grid keeps its items while reloading, so nothing blinks.
     */
    private fun reloadRecentAndView() {
        val c = activeClient()
        c.executeAsync({
            val recent = try {
                c.recentStickersSync()
            } catch (_: Throwable) {
                emptyList()
            }
            val cols = try {
                c.collectionsSync()
            } catch (_: Throwable) {
                null
            }
            val emos = try {
                c.emotionsSync()
            } catch (_: Throwable) {
                null
            }
            Triple(recent, cols, emos)
        }) { res ->
            mainHandler.post {
                val (recent, cols, emos) = res.getOrNull() ?: return@post
                refreshLocalizedChrome()
                recentAssets = recent
                if (!cols.isNullOrEmpty()) collections = cols
                if (emos != null) emotions = emos
                if (selectedEmotionId != null && emotions.none { it.id == selectedEmotionId }) selectedEmotionId = null
                if (selectedTab == TAB_RECENT && recentAssets.isEmpty()) {
                    selectedTab = collections.firstOrNull()?.id ?: TAB_FIRST_PACK
                }
                if (cols != null && errorMessage != null) {
                    errorMessage = null
                    isOfflineBanner = false
                }
                renderChips()
                rebuildTabs()
                loadCurrentGrid()
            }
        }
    }

    private fun scheduleFilterReload() {
        searchDebounce?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable { loadCurrentGrid() }
        searchDebounce = task
        mainHandler.postDelayed(task, 140)
    }

    private fun loadCurrentGrid() {
        val gen = ++loadGeneration
        val c = activeClient()
        val hasQuery = queryText.trim().isNotEmpty()
        val emo = selectedEmotionId

        tabsScroll.visibility = if (hasQuery || emo != null) GONE else VISIBLE
        if (tabsScroll.visibility == VISIBLE) {
            tabsScroll.post { loadVisiblePackTabCovers() }
        }

        if (hasQuery || emo != null) {
            isLoading = true
            errorMessage = null
            renderState()
            c.executeAsync({ c.searchSync(queryText, SearchOptions(emotion = emo, limit = 60)) }) { res ->
                mainHandler.post {
                    if (gen != loadGeneration) return@post
                    isLoading = false
                    res.fold(
                        onSuccess = { list ->
                            currentStickers = list
                            errorMessage = null
                            renderState()
                        },
                        onFailure = {
                            currentStickers = emptyList()
                            errorMessage = strings().loadError
                            renderState()
                        }
                    )
                }
            }
            return
        }

        if (selectedTab == TAB_RECENT) {
            isLoading = false
            errorMessage = null
            currentStickers = recentAssets
            renderState()
            return
        }

        val slug = selectedTab.takeIf { it != TAB_FIRST_PACK } ?: collections.firstOrNull()?.id
        if (slug == null) {
            currentStickers = emptyList()
            renderState()
            return
        }

        isLoading = true
        errorMessage = null
        renderState()
        c.executeAsync({ c.collectionSync(slug)?.stickers ?: emptyList() }) { res ->
            mainHandler.post {
                if (gen != loadGeneration) return@post
                isLoading = false
                res.fold(
                    onSuccess = { list ->
                        currentStickers = list
                        errorMessage = null
                        renderState()
                    },
                    onFailure = {
                        currentStickers = emptyList()
                        errorMessage = strings().loadError
                        renderState()
                    }
                )
            }
        }
    }

    private fun renderChips() {
        chipsContainer.removeAllViews()
        val s = strings()
        val filteredEmotions = emotionsFilter?.let { allow ->
            val set = allow.toHashSet()
            emotions.filter { it.id in set }
        } ?: emotions

        if (filteredEmotions.isEmpty()) return

        chipsContainer.addView(buildChipView(s.all, selectedEmotionId == null) {
            selectedEmotionId = null
            renderChips()
            loadCurrentGrid()
        })

        for (chip in filteredEmotions) {
            chipsContainer.addView(buildChipView(chip.label, selectedEmotionId == chip.id) {
                selectedEmotionId = if (selectedEmotionId == chip.id) null else chip.id
                renderChips()
                loadCurrentGrid()
            })
        }
    }

    private fun buildChipView(label: String, selected: Boolean, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#111827"))
            background = if (selected) {
                roundedBg(Color.parseColor("#111827"), dp(18), Color.parseColor("#111827"), dp(1))
            } else {
                roundedBg(Color.parseColor("#F9FAFB"), dp(18), Color.parseColor("#D1D5DB"), dp(1))
            }
            gravity = Gravity.CENTER
            minimumHeight = dp(38)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            layoutParams = MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(8)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun buildRecentTabButton(s: PickerStrings): TextView {
        return TextView(context).apply {
            text = s.recent
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            gravity = Gravity.CENTER
            minimumWidth = dp(48)
            minimumHeight = dp(44)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = MarginLayoutParams(LayoutParams.WRAP_CONTENT, dp(44)).apply {
                marginEnd = dp(8)
            }
            setOnClickListener {
                if (selectedTab != TAB_RECENT) {
                    selectedTab = TAB_RECENT
                    updateTabSelection()
                    loadCurrentGrid()
                }
            }
        }
    }

    private fun rebuildTabs() {
        tabLoadGeneration += 1
        tabsContainer.removeAllViews()
        recentTabButton = null
        packTabEntries.clear()
        val s = strings()

        if (recentAssets.isNotEmpty()) {
            val recentBtn = buildRecentTabButton(s)
            recentTabButton = recentBtn
            tabsContainer.addView(recentBtn)
        }

        for (col in collections) {
            val tabBox = FrameLayout(context).apply {
                contentDescription = s.packLabel(col.name)
                layoutParams = MarginLayoutParams(dp(44), dp(44)).apply {
                    marginEnd = dp(8)
                }
                setPadding(dp(4), dp(4), dp(4), dp(4))
                setOnClickListener {
                    if (selectedTab != col.id) {
                        selectedTab = col.id
                        updateTabSelection()
                        loadCurrentGrid()
                    }
                }
            }
            val coverImg = ImageView(context).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            tabBox.addView(coverImg, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            tabsContainer.addView(tabBox)
            packTabEntries.add(PackTabEntry(id = col.id, coverUrl = col.cover, box = tabBox, imageView = coverImg))
        }

        updateTabSelection()
        loadVisiblePackTabCovers()
        tabsScroll.post { loadVisiblePackTabCovers() }
    }

    private fun syncRecentTabVisibility() {
        val wantRecent = recentAssets.isNotEmpty()
        val existing = recentTabButton
        if (wantRecent && existing == null) {
            val btn = buildRecentTabButton(strings())
            recentTabButton = btn
            tabsContainer.addView(btn, 0)
            updateTabSelection()
            tabsScroll.post { loadVisiblePackTabCovers() }
        } else if (!wantRecent && existing != null) {
            tabsContainer.removeView(existing)
            recentTabButton = null
            updateTabSelection()
            tabsScroll.post { loadVisiblePackTabCovers() }
        }
    }

    private fun updateTabSelection() {
        recentTabButton?.let { btn ->
            val selected = selectedTab == TAB_RECENT
            btn.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            btn.setTextColor(if (selected) Color.WHITE else Color.parseColor("#111827"))
            btn.background = if (selected) {
                roundedBg(Color.parseColor("#111827"), dp(10), Color.parseColor("#111827"), dp(2))
            } else {
                roundedBg(Color.parseColor("#F3F4F6"), dp(10), Color.parseColor("#E5E7EB"), dp(1))
            }
        }
        for (entry in packTabEntries) {
            val selected = selectedTab == entry.id
            entry.box.background = if (selected) {
                roundedBg(Color.parseColor("#E5E7EB"), dp(10), Color.parseColor("#111827"), dp(2))
            } else {
                roundedBg(Color.parseColor("#F9FAFB"), dp(10), Color.parseColor("#E5E7EB"), dp(1))
            }
        }
    }

    /** Loads cover thumbnails only for pack tabs currently visible (plus a 1-tab edge buffer) in [tabsScroll]. */
    private fun loadVisiblePackTabCovers() {
        if (tabsScroll.visibility != VISIBLE) return
        val viewportWidth = tabsScroll.width
        if (viewportWidth <= 0 || packTabEntries.isEmpty()) return
        val c = activeClient()
        val scrollX = tabsScroll.scrollX
        val containerLeft = tabsContainer.left
        val preloadMargin = dp(56)
        val gen = tabLoadGeneration

        for (entry in packTabEntries) {
            val url = entry.coverUrl ?: continue
            if (entry.loadedUrl == url || entry.loadingUrl == url) continue
            val left = entry.box.left
            val right = entry.box.right
            if (left == 0 && right == 0) continue
            val boxLeftInScroll = left + containerLeft - scrollX
            val boxRightInScroll = right + containerLeft - scrollX
            if (boxRightInScroll < -preloadMargin || boxLeftInScroll > viewportWidth + preloadMargin) continue

            val cached = c.getCachedMediaSync(url, allowAnimation = false)
            if (cached != null) {
                entry.loadedUrl = url
                entry.loadingUrl = null
                entry.imageView.setImageDrawable(MediaDecoder.createDrawable(cached, resources))
            } else {
                entry.loadingUrl = url
                c.executeAsync({ c.loadMediaSync(url, allowAnimation = false) }) { res ->
                    mainHandler.post {
                        if (gen != tabLoadGeneration || entry.coverUrl != url) return@post
                        entry.loadingUrl = null
                        res.getOrNull()?.let { media ->
                            entry.loadedUrl = url
                            entry.imageView.setImageDrawable(MediaDecoder.createDrawable(media, resources))
                        }
                    }
                }
            }
        }
    }

    private fun renderState() {
        val s = strings()
        offlineBanner.visibility = if (isOfflineBanner) VISIBLE else GONE
        offlineBanner.text = s.offline

        loadingView.visibility = if (isLoading && currentStickers.isEmpty()) VISIBLE else GONE
        val hasError = errorMessage != null
        errorStateBox.visibility = if (hasError) VISIBLE else GONE
        errorTextView.text = errorMessage ?: ""

        val showEmpty = !isLoading && !hasError && currentStickers.isEmpty() &&
            (queryText.trim().isNotEmpty() || selectedEmotionId != null)
        emptyStateBox.visibility = if (showEmpty) VISIBLE else GONE
        if (showEmpty) {
            val qLabel = queryText.trim().ifEmpty {
                emotions.firstOrNull { it.id == selectedEmotionId }?.label ?: ""
            }
            emptyTitleView.text = s.noResults(qLabel)
            emptyHintView.text = s.noResultsHint
        }

        gridView.visibility = if (!hasError && !showEmpty && currentStickers.isNotEmpty()) VISIBLE else GONE
        gridAdapter.notifyDataSetChanged()
    }

    private fun removeWithdrawnSticker(id: String) {
        val hadRecent = recentAssets.isNotEmpty()
        currentStickers = currentStickers.filter { it.id != id }
        recentAssets = recentAssets.filter { it.id != id }
        if (hadRecent != recentAssets.isNotEmpty()) {
            syncRecentTabVisibility()
        }
        renderState()
    }

    private fun handleStickerTapped(asset: Asset) {
        val c = activeClient()
        if (c.isWithdrawn(asset.id)) {
            removeWithdrawnSticker(asset.id)
            return
        }
        // Resolve full Asset (pack JSON A) on selection per ASSET.md §2; drop cell on WITHDRAWN, fallback offline.
        c.executeAsync({
            try {
                TapResult.Ok(c.getSync(asset.id, includeKeywords = true) ?: asset)
            } catch (e: KwayriException) {
                if (e.code == KwayriErrorCode.WITHDRAWN) TapResult.Withdrawn
                else TapResult.Ok(asset)
            } catch (_: Throwable) {
                if (c.isWithdrawn(asset.id)) TapResult.Withdrawn else TapResult.Ok(asset)
            }
        }) { res ->
            mainHandler.post {
                when (val outcome = res.getOrDefault(TapResult.Ok(asset))) {
                    is TapResult.Withdrawn -> removeWithdrawnSticker(asset.id)
                    is TapResult.Ok -> {
                        val full = outcome.asset
                        c.recordRecent(full.id)
                        c.signal(
                            type = TelemetrySignalType.PICK,
                            data = TelemetrySignalData(
                                stickerId = full.id,
                                variantId = null,
                                packId = full.collection.id,
                                lang = c.lang
                            )
                        )
                        onSelect?.invoke(full)
                    }
                }
            }
        }
    }

    private inner class StickerGridAdapter : BaseAdapter() {
        override fun getCount(): Int = currentStickers.size
        override fun getItem(position: Int): Asset = currentStickers[position]
        override fun getItemId(position: Int): Long = currentStickers[position].id.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val container = (convertView as? FrameLayout) ?: FrameLayout(context).apply {
                val cellSize = dp(80)
                layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellSize)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                val stickerView = KwayriStickerView(context)
                addView(
                    stickerView,
                    FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
                )
            }
            val asset = currentStickers[position]
            val stickerView = container.getChildAt(0) as KwayriStickerView
            val s = strings()
            container.contentDescription = s.stickerLabel(asset.title)
            stickerView.contentDescription = s.stickerLabel(asset.title)
            stickerView.bindAsset(asset, activeClient(), animate = false)
            container.setOnClickListener { handleStickerTapped(asset) }
            return container
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun roundedBg(fillColor: Int, radiusPx: Int, strokeColor: Int, strokeWidthPx: Int): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = radiusPx.toFloat()
            setStroke(strokeWidthPx, strokeColor)
        }
    }

    companion object {
        private const val TAB_RECENT = "__recent__"
        private const val TAB_FIRST_PACK = "__first__"
    }
}
