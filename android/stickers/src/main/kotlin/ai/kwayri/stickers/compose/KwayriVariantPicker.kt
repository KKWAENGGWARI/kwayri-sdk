package ai.kwayri.stickers.compose

import ai.kwayri.stickers.DecodedStickerMedia
import ai.kwayri.stickers.KwayriChange
import ai.kwayri.stickers.KwayriClient
import ai.kwayri.stickers.KwayriVariants
import ai.kwayri.stickers.MediaDecoder
import ai.kwayri.stickers.PickerStrings
import ai.kwayri.stickers.TelemetrySignalData
import ai.kwayri.stickers.TelemetrySignalType
import ai.kwayri.stickers.ToAsset
import ai.kwayri.stickers.VariantSelection
import android.graphics.drawable.Animatable
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

private data class VariantCellItem(
    val variantId: String?,
    val url: String,
    val label: String,
    val animated: Boolean
)

private val VariantAccentColor = Color(0xFF3D4DF5)
private val VariantCellBgColor = Color(0xFFF4F5F8)

/**
 * Jetpack Compose horizontal motion picker for one sticker (ASSET.md §6.3).
 *
 * - First cell: still sticker image (`variantId = null`, accessibility label = `still`)
 * - Following cells: published variants in best order playing live (`files.motion`),
 *   accessibility label = `animationBy` (`@handle` or `creatorId`)
 * - If 0 variants exist, displays only the still cell.
 * - Selected cell shows an accent border + top-right checkmark badge.
 */
@Composable
fun KwayriVariantPicker(
    id: String,
    onSelect: (VariantSelection) -> Unit,
    modifier: Modifier = Modifier,
    value: String? = null,
    by: String? = null,
    lang: String? = null,
    size: Dp = 64.dp,
    client: KwayriClient? = null
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val activeClient = rememberKwayriClient(client)
    val effectiveLang = lang ?: activeClient.lang
    val strings = remember(context, effectiveLang) { PickerStrings(context, effectiveLang) }

    var revision by remember { mutableIntStateOf(0) }
    var items by remember(id, activeClient, by) { mutableStateOf<List<VariantCellItem>>(emptyList()) }
    var selectedVariantId by remember(id) { mutableStateOf(value) }

    LaunchedEffect(value) {
        selectedVariantId = value
    }

    DisposableEffect(activeClient) {
        val unsub = activeClient.subscribe { change ->
            if (change == KwayriChange.UPDATE) revision++
        }
        onDispose { unsub() }
    }

    LaunchedEffect(id, activeClient, by, effectiveLang, size, density.density, revision) {
        if (id.isBlank()) {
            items = emptyList()
            return@LaunchedEffect
        }
        val asset = try {
            activeClient.draw(id)
        } catch (_: Throwable) {
            null
        }
        if (asset == null) {
            items = emptyList()
            return@LaunchedEffect
        }
        val variants = try {
            activeClient.variants(asset.id, by = by)
        } catch (_: Throwable) {
            emptyList()
        }
        val still = ToAsset.pickFile(
            asset = asset,
            size = size.value.toDouble(),
            scale = density.density.toDouble(),
            animate = false
        )
        val out = ArrayList<VariantCellItem>(1 + variants.size)
        if (still != null) {
            out.add(
                VariantCellItem(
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
                VariantCellItem(
                    variantId = v.id,
                    url = motionUrl,
                    label = strings.variantLabel(v),
                    animated = true
                )
            )
        }
        items = out
    }

    LazyRow(
        modifier = modifier,
        contentPadding = PaddingValues(4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(items, key = { it.variantId ?: "__still__" }) { item ->
            val isSelected = selectedVariantId == item.variantId
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(RoundedCornerShape(14.dp))
                    .background(VariantCellBgColor)
                    .border(
                        width = 2.dp,
                        color = if (isSelected) VariantAccentColor else Color.Transparent,
                        shape = RoundedCornerShape(14.dp)
                    )
                    .semantics {
                        contentDescription = item.label
                        selected = isSelected
                    }
                    .clickable(role = Role.Button) {
                        selectedVariantId = item.variantId
                        activeClient.signal(
                            type = if (item.variantId != null) TelemetrySignalType.VARIANT_PICK else TelemetrySignalType.PICK,
                            data = TelemetrySignalData(
                                stickerId = id,
                                variantId = item.variantId,
                                packId = ToAsset.packOfSticker(id),
                                lang = activeClient.lang
                            )
                        )
                        onSelect(VariantSelection(stickerId = id, variantId = item.variantId))
                    }
                    .padding(4.dp)
            ) {
                VariantCellImage(
                    url = item.url,
                    animated = item.animated,
                    client = activeClient
                )
                if (isSelected) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(VariantAccentColor),
                        contentAlignment = Alignment.Center
                    ) {
                        BasicText(
                            text = "✓",
                            style = TextStyle(
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun VariantCellImage(
    url: String,
    animated: Boolean,
    client: KwayriClient
) {
    var media by remember(url, animated, client) {
        mutableStateOf(client.getCachedMediaSync(url, allowAnimation = animated))
    }
    LaunchedEffect(url, animated, client) {
        if (media == null) {
            media = try {
                client.loadMedia(url, allowAnimation = animated)
            } catch (_: Throwable) {
                null
            }
        }
    }
    when (val m = media) {
        is DecodedStickerMedia.StaticBitmap -> {
            Image(
                bitmap = m.bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize()
            )
        }
        is DecodedStickerMedia.AnimatedWebP -> {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    ImageView(ctx).apply {
                        scaleType = ImageView.ScaleType.FIT_CENTER
                        importantForAccessibility = ImageView.IMPORTANT_FOR_ACCESSIBILITY_NO
                    }
                },
                update = { view ->
                    if (view.tag !== m) {
                        (view.drawable as? Animatable)?.stop()
                        val d = MediaDecoder.createDrawable(m, view.resources, repeatOnce = false)
                        view.setImageDrawable(d)
                        view.tag = m
                    }
                    val anim = view.drawable as? Animatable
                    if (anim != null && !anim.isRunning) {
                        anim.start()
                    }
                },
                onRelease = { view ->
                    (view.drawable as? Animatable)?.stop()
                    view.setImageDrawable(null)
                }
            )
        }
        null -> Unit
    }
}
