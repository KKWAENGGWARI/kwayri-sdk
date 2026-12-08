package ai.kwayri.stickers.compose

import ai.kwayri.stickers.Asset
import ai.kwayri.stickers.Attribution
import ai.kwayri.stickers.CollectionSummary
import ai.kwayri.stickers.DecodedStickerMedia
import ai.kwayri.stickers.EmotionChip
import ai.kwayri.stickers.KwayriChange
import ai.kwayri.stickers.KwayriClient
import ai.kwayri.stickers.KwayriErrorCode
import ai.kwayri.stickers.KwayriException
import ai.kwayri.stickers.PickerStrings
import ai.kwayri.stickers.SearchOptions
import ai.kwayri.stickers.TelemetrySignalData
import ai.kwayri.stickers.TelemetrySignalType
import ai.kwayri.stickers.ToAsset
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val TAB_RECENT = "__recent__"

/**
 * Jetpack Compose sticker picker using Compose Foundation only (no Material dependency).
 */
@Composable
fun KwayriPicker(
    onSelect: (Asset) -> Unit,
    modifier: Modifier = Modifier,
    lang: String? = null,
    emotions: List<String>? = null,
    client: KwayriClient? = null
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val baseClient = rememberKwayriClient(client)
    var baseUpdateRevision by remember(baseClient) { mutableIntStateOf(0) }
    DisposableEffect(baseClient) {
        val unsub = baseClient.subscribe { change ->
            if (change == KwayriChange.UPDATE) baseUpdateRevision++
        }
        onDispose { unsub() }
    }
    val activeClient = remember(baseClient, lang, baseUpdateRevision) {
        baseClient.forLang(lang)
    }
    var updateRevision by remember(activeClient) { mutableIntStateOf(0) }
    var recentRevision by remember(activeClient) { mutableIntStateOf(0) }
    var reloadTrigger by remember(activeClient) { mutableIntStateOf(0) }
    var gridReloadTrigger by remember(activeClient) { mutableIntStateOf(0) }

    val effectiveLang = remember(lang, activeClient, updateRevision, baseUpdateRevision) {
        lang ?: activeClient.lang
    }
    val strings = remember(context, effectiveLang) { PickerStrings(context, effectiveLang) }
    val scope = rememberCoroutineScope()

    var collections by remember(activeClient) { mutableStateOf<List<CollectionSummary>>(emptyList()) }
    var allEmotions by remember(activeClient) { mutableStateOf<List<EmotionChip>>(emptyList()) }
    var recentAssets by remember(activeClient) { mutableStateOf<List<Asset>>(emptyList()) }
    var gridStickers by remember(activeClient) { mutableStateOf<List<Asset>>(emptyList()) }

    var query by remember { mutableStateOf("") }
    var debouncedQuery by remember { mutableStateOf("") }
    var selectedEmotion by remember { mutableStateOf<String?>(null) }
    var selectedTab by remember(activeClient) { mutableStateOf<String?>(null) }
    var isLoading by remember(activeClient) { mutableStateOf(true) }
    var loadError by remember(activeClient) { mutableStateOf<String?>(null) }
    var offlineWithRecent by remember(activeClient) { mutableStateOf(false) }

    DisposableEffect(activeClient) {
        val unsub = activeClient.subscribe { change ->
            when (change) {
                KwayriChange.UPDATE -> updateRevision++
                KwayriChange.RECENT -> recentRevision++
            }
        }
        onDispose { unsub() }
    }

    LaunchedEffect(query) {
        if (query.isBlank()) {
            debouncedQuery = ""
        } else {
            delay(140)
            debouncedQuery = query
        }
    }

    // Initial load & explicit Retry: recent, collections, emotion chips
    LaunchedEffect(activeClient, reloadTrigger) {
        isLoading = true
        loadError = null
        offlineWithRecent = false
        if (reloadTrigger > 0) {
            activeClient.refresh()
        }
        val rec = try {
            activeClient.recentStickers()
        } catch (_: Throwable) {
            emptyList()
        }
        recentAssets = rec
        try {
            val cols = activeClient.collections()
            val emos = try {
                activeClient.emotions()
            } catch (_: Throwable) {
                emptyList()
            }
            collections = cols
            allEmotions = emos
            if (selectedTab == null ||
                (selectedTab == TAB_RECENT && rec.isEmpty()) ||
                (selectedTab != TAB_RECENT && cols.none { it.id == selectedTab })
            ) {
                selectedTab = if (rec.isNotEmpty()) TAB_RECENT else cols.firstOrNull()?.id
            }
            if (selectedEmotion != null && emos.none { it.id == selectedEmotion }) {
                selectedEmotion = null
            }
            isLoading = false
            gridReloadTrigger++
        } catch (_: Throwable) {
            isLoading = false
            if (rec.isNotEmpty()) {
                offlineWithRecent = true
                selectedTab = TAB_RECENT
                gridStickers = rec
            } else {
                loadError = strings.loadError
            }
        }
    }

    // Only recent list changed (S4 `RECENT`): update recent tab data without reloading packs/chips/other tabs.
    LaunchedEffect(activeClient, recentRevision) {
        if (recentRevision > 0) {
            val rec = try {
                activeClient.recentStickers()
            } catch (_: Throwable) {
                emptyList()
            }
            recentAssets = rec
            if (selectedTab == TAB_RECENT && rec.isEmpty()) {
                selectedTab = collections.firstOrNull()?.id
            }
        }
    }

    // The client changed (new catalog, another language file, or a withdrawal):
    // refresh recents, pack names and chips in place; the grid loader below also re-runs on `updateRevision`.
    LaunchedEffect(activeClient, updateRevision) {
        if (updateRevision > 0) {
            val rec = try {
                activeClient.recentStickers()
            } catch (_: Throwable) {
                emptyList()
            }
            recentAssets = rec
            val cols = try {
                activeClient.collections()
            } catch (_: Throwable) {
                null
            }
            if (!cols.isNullOrEmpty()) {
                collections = cols
                if (loadError != null) loadError = null
                offlineWithRecent = false
            }
            try {
                allEmotions = activeClient.emotions()
            } catch (_: Throwable) {
            }
            if (selectedEmotion != null && allEmotions.none { it.id == selectedEmotion }) selectedEmotion = null
            if (selectedTab == TAB_RECENT && rec.isEmpty()) {
                selectedTab = collections.firstOrNull()?.id
            }
            if (selectedTab == null) selectedTab = collections.firstOrNull()?.id
        }
    }

    // Grid content loader (only reacts to `recentAssets` when actually showing the Recent tab)
    val recentGridKey: Any = if (debouncedQuery.trim().isEmpty() && selectedEmotion == null && selectedTab == TAB_RECENT) {
        recentAssets
    } else {
        Unit
    }
    LaunchedEffect(activeClient, debouncedQuery, selectedEmotion, selectedTab, updateRevision, gridReloadTrigger, recentGridKey) {
        val hasQuery = debouncedQuery.trim().isNotEmpty()
        val emo = selectedEmotion
        if (hasQuery || emo != null) {
            isLoading = true
            loadError = null
            try {
                gridStickers = activeClient.search(debouncedQuery, SearchOptions(emotion = emo, limit = 60))
            } catch (_: Throwable) {
                gridStickers = emptyList()
                loadError = strings.loadError
            } finally {
                isLoading = false
            }
            return@LaunchedEffect
        }

        val tab = selectedTab ?: return@LaunchedEffect
        if (tab == TAB_RECENT) {
            gridStickers = recentAssets
            loadError = null
            isLoading = false
            return@LaunchedEffect
        }

        isLoading = true
        loadError = null
        try {
            gridStickers = activeClient.collection(tab)?.stickers ?: emptyList()
        } catch (_: Throwable) {
            gridStickers = emptyList()
            loadError = strings.loadError
        } finally {
            isLoading = false
        }
    }

    val visibleEmotions = remember(allEmotions, emotions) {
        if (emotions == null) allEmotions
        else {
            val allow = emotions.toHashSet()
            allEmotions.filter { it.id in allow }
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(Color.White)
    ) {
        // 1. Search bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFFF3F4F6))
                .border(1.dp, Color(0xFFD1D5DB), RoundedCornerShape(12.dp))
                .padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
                    .semantics { contentDescription = strings.searchLabel },
                contentAlignment = Alignment.CenterStart
            ) {
                if (query.isEmpty()) {
                    BasicText(
                        text = strings.searchPlaceholder,
                        style = TextStyle(color = Color(0xFF6B7280), fontSize = 15.sp)
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    textStyle = TextStyle(color = Color(0xFF111827), fontSize = 15.sp),
                    cursorBrush = SolidColor(Color(0xFF111827)),
                    modifier = Modifier.fillMaxWidth()
                )
            }
            if (query.isNotEmpty()) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .semantics { contentDescription = strings.clear }
                        .clickable { query = "" },
                    contentAlignment = Alignment.Center
                ) {
                    BasicText(
                        text = "×",
                        style = TextStyle(color = Color(0xFF374151), fontSize = 20.sp, fontWeight = FontWeight.Medium)
                    )
                }
            }
        }

        // 2. Emotion chips
        if (visibleEmotions.isNotEmpty()) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "__all__") {
                    PickerChip(
                        label = strings.all,
                        selected = selectedEmotion == null,
                        onClick = { selectedEmotion = null }
                    )
                }
                items(visibleEmotions, key = { it.id }) { chip ->
                    PickerChip(
                        label = chip.label,
                        selected = selectedEmotion == chip.id,
                        onClick = {
                            selectedEmotion = if (selectedEmotion == chip.id) null else chip.id
                        }
                    )
                }
            }
        }

        // 3. Offline notice (when showing cached recent stickers offline)
        if (offlineWithRecent) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color(0xFFF3F4F6))
                    .padding(horizontal = 14.dp, vertical = 8.dp)
            ) {
                BasicText(
                    text = strings.offline,
                    style = TextStyle(color = Color(0xFF1F2937), fontSize = 13.sp)
                )
            }
        }

        // 4. Recent + Pack tabs (hidden during active search / emotion filter)
        if (debouncedQuery.trim().isEmpty() && selectedEmotion == null && (recentAssets.isNotEmpty() || collections.isNotEmpty())) {
            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (recentAssets.isNotEmpty()) {
                    item(key = TAB_RECENT) {
                        val isSel = selectedTab == TAB_RECENT
                        Box(
                            modifier = Modifier
                                .height(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (isSel) Color(0xFF111827) else Color(0xFFF3F4F6))
                                .border(
                                    width = if (isSel) 2.dp else 1.dp,
                                    color = if (isSel) Color(0xFF111827) else Color(0xFFE5E7EB),
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable { selectedTab = TAB_RECENT }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            BasicText(
                                text = strings.recent,
                                style = TextStyle(
                                    color = if (isSel) Color.White else Color(0xFF111827),
                                    fontSize = 13.sp,
                                    fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal
                                )
                            )
                        }
                    }
                }
                items(collections, key = { it.id }) { col ->
                    val isSel = selectedTab == col.id
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (isSel) Color(0xFFE5E7EB) else Color(0xFFF9FAFB))
                            .border(
                                width = if (isSel) 2.dp else 1.dp,
                                color = if (isSel) Color(0xFF111827) else Color(0xFFE5E7EB),
                                shape = RoundedCornerShape(10.dp)
                            )
                            .semantics { contentDescription = strings.packLabel(col.name) }
                            .clickable { selectedTab = col.id }
                            .padding(4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        col.cover?.let { coverUrl ->
                            PickerThumbImage(url = coverUrl, client = activeClient, contentDescription = null)
                        }
                    }
                }
            }
        }

        // 5. Grid / States
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when {
                loadError != null -> {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        BasicText(
                            text = loadError ?: strings.loadError,
                            style = TextStyle(
                                color = Color(0xFF111827),
                                fontSize = 14.sp,
                                textAlign = TextAlign.Center
                            )
                        )
                        Spacer(modifier = Modifier.height(12.dp))
                        Box(
                            modifier = Modifier
                                .height(44.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF111827))
                                .clickable { reloadTrigger++ }
                                .padding(horizontal = 20.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            BasicText(
                                text = strings.retry,
                                style = TextStyle(color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            )
                        }
                    }
                }
                isLoading && gridStickers.isEmpty() -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .semantics { contentDescription = strings.loading },
                        contentAlignment = Alignment.Center
                    ) {
                        BasicText(
                            text = strings.loading,
                            style = TextStyle(color = Color(0xFF6B7280), fontSize = 14.sp)
                        )
                    }
                }
                !isLoading && gridStickers.isEmpty() && (debouncedQuery.trim().isNotEmpty() || selectedEmotion != null) -> {
                    val qDisplay = debouncedQuery.trim().ifEmpty {
                        allEmotions.firstOrNull { it.id == selectedEmotion }?.label ?: ""
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        BasicText(
                            text = strings.noResults(qDisplay),
                            style = TextStyle(
                                color = Color(0xFF111827),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        BasicText(
                            text = strings.noResultsHint,
                            style = TextStyle(
                                color = Color(0xFF4B5563),
                                fontSize = 13.sp,
                                textAlign = TextAlign.Center
                            )
                        )
                    }
                }
                else -> {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(4),
                        contentPadding = PaddingValues(12.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(gridStickers, key = { it.id }) { asset ->
                            val thumbFile = remember(asset) {
                                ToAsset.pickFile(asset, size = 80.0, scale = 2.0, animate = false)
                            }
                            Box(
                                modifier = Modifier
                                    .aspectRatio(1f)
                                    .clip(RoundedCornerShape(8.dp))
                                    .semantics { contentDescription = strings.stickerLabel(asset.title) }
                                    .clickable {
                                        if (activeClient.isWithdrawn(asset.id)) {
                                            gridStickers = gridStickers.filter { it.id != asset.id }
                                            recentAssets = recentAssets.filter { it.id != asset.id }
                                            return@clickable
                                        }
                                        scope.launch {
                                            val full = try {
                                                activeClient.get(asset.id) ?: asset
                                            } catch (err: KwayriException) {
                                                if (err.code == KwayriErrorCode.WITHDRAWN) {
                                                    gridStickers = gridStickers.filter { it.id != asset.id }
                                                    recentAssets = recentAssets.filter { it.id != asset.id }
                                                    return@launch
                                                }
                                                asset
                                            } catch (_: Throwable) {
                                                if (activeClient.isWithdrawn(asset.id)) {
                                                    gridStickers = gridStickers.filter { it.id != asset.id }
                                                    recentAssets = recentAssets.filter { it.id != asset.id }
                                                    return@launch
                                                }
                                                asset
                                            }
                                            activeClient.recordRecent(full.id)
                                            activeClient.signal(
                                                type = TelemetrySignalType.PICK,
                                                data = TelemetrySignalData(
                                                    stickerId = full.id,
                                                    variantId = null,
                                                    packId = full.collection.id,
                                                    lang = activeClient.lang
                                                )
                                            )
                                            onSelect(full)
                                        }
                                    }
                                    .padding(4.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                thumbFile?.let { f ->
                                    PickerThumbImage(
                                        url = f.url,
                                        client = activeClient,
                                        contentDescription = strings.stickerLabel(asset.title)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // 6. Fixed attribution footer (never translated)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(Color(0xFFE5E7EB))
        )
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clickable {
                    try {
                        uriHandler.openUri(Attribution.DEFAULT_URL)
                    } catch (_: Throwable) {
                    }
                },
            contentAlignment = Alignment.Center
        ) {
            BasicText(
                text = Attribution.DEFAULT_TEXT,
                style = TextStyle(color = Color(0xFF4B5563), fontSize = 12.sp)
            )
        }
    }
}

@Composable
private fun PickerChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(38.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (selected) Color(0xFF111827) else Color(0xFFF9FAFB))
            .border(
                width = 1.dp,
                color = if (selected) Color(0xFF111827) else Color(0xFFD1D5DB),
                shape = RoundedCornerShape(18.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        BasicText(
            text = label,
            style = TextStyle(
                color = if (selected) Color.White else Color(0xFF111827),
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal
            )
        )
    }
}

@Composable
private fun PickerThumbImage(
    url: String,
    client: KwayriClient,
    contentDescription: String?
) {
    var media by remember(url, client) {
        mutableStateOf(client.getCachedMediaSync(url, allowAnimation = false))
    }
    LaunchedEffect(url, client) {
        if (media == null) {
            media = try {
                client.loadMedia(url, allowAnimation = false)
            } catch (_: Throwable) {
                null
            }
        }
    }
    val bmp = (media as? DecodedStickerMedia.StaticBitmap)?.bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
        )
    } else {
        Spacer(modifier = Modifier.width(1.dp))
    }
}
