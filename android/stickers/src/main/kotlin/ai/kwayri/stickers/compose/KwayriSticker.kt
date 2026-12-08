package ai.kwayri.stickers.compose

import ai.kwayri.stickers.Asset
import ai.kwayri.stickers.DecodedStickerMedia
import ai.kwayri.stickers.Kwayri
import ai.kwayri.stickers.KwayriAnimate
import ai.kwayri.stickers.KwayriChange
import ai.kwayri.stickers.KwayriClient
import ai.kwayri.stickers.KwayriConfig
import ai.kwayri.stickers.KwayriErrorCode
import ai.kwayri.stickers.KwayriException
import ai.kwayri.stickers.KwayriRepeat
import ai.kwayri.stickers.KwayriTrigger
import ai.kwayri.stickers.KwayriVariants
import ai.kwayri.stickers.MediaDecoder
import ai.kwayri.stickers.TelemetryConfig
import ai.kwayri.stickers.ToAsset
import ai.kwayri.stickers.Variant
import android.graphics.drawable.Animatable
import android.graphics.drawable.Animatable2
import android.graphics.drawable.Drawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.delay

val LocalKwayriClient = staticCompositionLocalOf<KwayriClient?> { null }

@Composable
fun KwayriProvider(
    client: KwayriClient? = null,
    lang: String? = null,
    origin: String = KwayriConfig.DEFAULT_ORIGIN,
    key: String? = null,
    telemetry: TelemetryConfig = TelemetryConfig(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val resolved = remember(client, lang, origin, key, telemetry) {
        client ?: KwayriClient(
            context,
            KwayriConfig(lang = lang, origin = origin, key = key, telemetry = telemetry)
        )
    }
    // A client this provider made is this provider's to close (lifecycle callback, worker threads);
    // a client passed in belongs to the app.
    if (client == null) {
        DisposableEffect(resolved) {
            onDispose { resolved.close() }
        }
    }
    CompositionLocalProvider(LocalKwayriClient provides resolved) {
        content()
    }
}

@Composable
fun rememberKwayriClient(override: KwayriClient? = null): KwayriClient {
    val context = LocalContext.current
    val fromLocal = LocalKwayriClient.current
    return remember(override, fromLocal, context) {
        override ?: fromLocal ?: Kwayri.defaultClient(context)
    }
}

/**
 * Jetpack Compose single-sticker component (ASSET.md §6.2).
 *
 * - `animate`: `"off"` (default, still picture) | `"best"` | `"random"` | `"<variantId>"`
 * - `by`: optional creatorId filter
 * - `trigger`: `"visible"` (default) | `"hover"` (treated as `"press"` on Android) | `"press"`
 * - `repeat`: `"loop"` (default) | `"1"` (play once using `files.once` when available, holding last
 *   frame; otherwise plays `files.motion` for `durationMs` and returns to resting still/poster)
 * - Withdrawn or unavailable variants fall back cleanly to the still picture.
 * - Withdrawn stickers render an empty placeholder + single console warning.
 */
@Composable
fun KwayriSticker(
    id: String,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    animate: String? = KwayriAnimate.OFF,
    by: String? = null,
    trigger: String = KwayriTrigger.VISIBLE,
    repeat: String = KwayriRepeat.LOOP,
    contentDescription: String? = null,
    client: KwayriClient? = null,
    onLoad: ((Asset) -> Unit)? = null,
    onError: ((Throwable) -> Unit)? = null
) {
    val activeClient = rememberKwayriClient(client)
    val density = LocalDensity.current
    val normAnimate = KwayriVariants.normalizeAnimate(animate)
    val effectiveTrigger = if (trigger == KwayriTrigger.HOVER) KwayriTrigger.PRESS else trigger.ifBlank { KwayriTrigger.VISIBLE }
    val isOnce = repeat == KwayriRepeat.ONCE

    var revision by remember { mutableIntStateOf(0) }
    var assetState by remember(id, activeClient) { mutableStateOf<Asset?>(null) }
    var variantState by remember(id, activeClient, normAnimate, by) { mutableStateOf<Variant?>(null) }
    var pickedRandomId by remember(id, activeClient, normAnimate, by) { mutableStateOf<String?>(null) }

    var restingMedia by remember(id, activeClient) { mutableStateOf<DecodedStickerMedia?>(null) }
    var playingMedia by remember(id, activeClient) { mutableStateOf<DecodedStickerMedia?>(null) }
    var warnedId by remember { mutableStateOf<String?>(null) }
    var isVisibleOnScreen by remember { mutableStateOf(true) }

    var isPlaying by remember(variantState?.id, isOnce, effectiveTrigger) { mutableStateOf(false) }
    var hasPlayedOnce by remember(variantState?.id, isOnce, effectiveTrigger) { mutableStateOf(false) }
    var playRun by remember(variantState?.id, isOnce, effectiveTrigger) { mutableIntStateOf(0) }

    DisposableEffect(activeClient) {
        val unsub = activeClient.subscribe { change ->
            if (change == KwayriChange.UPDATE) revision++
        }
        onDispose { unsub() }
    }

    // 1. Load Asset & resolve Variant (skips variant index completely when animate == "off")
    LaunchedEffect(id, activeClient, normAnimate, by, revision) {
        if (id.isBlank()) {
            assetState = null
            variantState = null
            restingMedia = null
            playingMedia = null
            return@LaunchedEffect
        }
        if (activeClient.isWithdrawn(id)) {
            assetState = null
            variantState = null
            restingMedia = null
            playingMedia = null
            if (warnedId != id) {
                warnedId = id
                activeClient.logWithdrawnWarning(id)
            }
            return@LaunchedEffect
        }
        try {
            val asset = activeClient.draw(id)
            if (asset == null) {
                assetState = null
                variantState = null
                restingMedia = null
                playingMedia = null
                return@LaunchedEffect
            }
            assetState = asset
            if (KwayriVariants.isAnimateOff(normAnimate)) {
                variantState = null
            } else {
                val variants = try {
                    activeClient.variants(asset.id, by = by)
                } catch (_: Throwable) {
                    emptyList()
                }
                val chosenId = if (normAnimate == KwayriAnimate.RANDOM) {
                    val prev = pickedRandomId
                    if (prev != null && variants.any { it.id == prev }) {
                        prev
                    } else {
                        KwayriVariants.chooseVariant(variants, animate = KwayriAnimate.RANDOM).also {
                            pickedRandomId = it
                        }
                    }
                } else {
                    KwayriVariants.chooseVariant(variants, animate = normAnimate)
                }
                variantState = if (chosenId != null) variants.firstOrNull { it.id == chosenId } else null
            }
        } catch (err: Throwable) {
            if (err is KwayriException && err.code == KwayriErrorCode.WITHDRAWN) {
                assetState = null
                variantState = null
                restingMedia = null
                playingMedia = null
                if (warnedId != id) {
                    warnedId = id
                    activeClient.logWithdrawnWarning(id)
                }
            } else {
                restingMedia = null
                playingMedia = null
                onError?.invoke(err)
            }
        }
    }

    // 2. Load resting image (poster or size-appropriate still)
    val restingFile = remember(assetState, variantState, size, density.density) {
        val asset = assetState ?: return@remember null
        variantState?.files?.poster ?: ToAsset.pickFile(
            asset = asset,
            size = size.value.toDouble(),
            scale = density.density.toDouble(),
            animate = false
        )
    }

    LaunchedEffect(restingFile?.url, activeClient) {
        val file = restingFile
        if (file == null) {
            restingMedia = null
            return@LaunchedEffect
        }
        try {
            val media = activeClient.getCachedMediaSync(file.url, allowAnimation = false)
                ?: activeClient.loadMedia(file.url, allowAnimation = false)
            restingMedia = media
            val asset = assetState
            if (media != null && asset != null && variantState == null) {
                onLoad?.invoke(asset)
            }
        } catch (err: Throwable) {
            if (variantState == null) {
                restingMedia = null
                onError?.invoke(err)
            }
        }
    }

    // 3. Load active variant motion/once file
    val activePlayFile = remember(variantState, repeat) {
        KwayriVariants.playFile(variantState, repeat = repeat)
    }

    LaunchedEffect(activePlayFile?.url, activeClient) {
        val file = activePlayFile
        if (file == null) {
            playingMedia = null
            return@LaunchedEffect
        }
        try {
            val media = activeClient.getCachedMediaSync(file.url, allowAnimation = true)
                ?: activeClient.loadMedia(file.url, allowAnimation = true)
            playingMedia = media
            val asset = assetState
            val variant = variantState
            if (media != null && asset != null) {
                onLoad?.invoke(
                    if (variant != null) KwayriVariants.withVariant(asset, variant, activeClient.site) else asset
                )
            }
        } catch (err: Throwable) {
            playingMedia = null
            if (restingMedia == null) {
                onError?.invoke(err)
            }
        }
    }

    // 4. Visibility trigger driver
    LaunchedEffect(variantState?.id, effectiveTrigger, isOnce, isVisibleOnScreen, playingMedia) {
        val variant = variantState
        if (variant == null || playingMedia == null) {
            isPlaying = false
            return@LaunchedEffect
        }
        if (effectiveTrigger == KwayriTrigger.VISIBLE) {
            if (isVisibleOnScreen) {
                if (!(isOnce && hasPlayedOnce) && !isPlaying) {
                    hasPlayedOnce = true
                    playRun += 1
                    isPlaying = true
                }
            } else if (!isOnce) {
                isPlaying = false
            }
        } else if (!isVisibleOnScreen && !isOnce) {
            isPlaying = false
        }
    }

    // 5. Fallback play-once timer when files.once is absent and durationMs is known
    LaunchedEffect(playRun, isPlaying, variantState?.id, isOnce) {
        val variant = variantState
        if (isPlaying && isOnce && variant != null && variant.files.once == null) {
            val dur = variant.durationMs
            if (dur != null && dur > 0) {
                delay(dur.toLong())
                isPlaying = false
            }
        }
    }

    val variant = variantState
    val showMotion = isPlaying && variant != null && playingMedia != null
    val activeMedia = if (showMotion) playingMedia else restingMedia
    val desc = contentDescription ?: assetState?.title
    val interactive = variant != null && effectiveTrigger == KwayriTrigger.PRESS

    Box(
        modifier = modifier
            .size(size)
            .onGloballyPositioned { coords ->
                val bounds = coords.boundsInWindow()
                isVisibleOnScreen = !bounds.isEmpty && bounds.bottom > 0f && bounds.right > 0f
            }
            .let { m ->
                if (interactive) {
                    m.clickable(role = Role.Button) {
                        if (isPlaying && !isOnce) {
                            isPlaying = false
                        } else {
                            hasPlayedOnce = true
                            playRun += 1
                            isPlaying = true
                        }
                    }
                } else {
                    m
                }
            }
            .let { m -> if (!desc.isNullOrBlank()) m.semantics { this.contentDescription = desc } else m }
    ) {
        when (val media = activeMedia) {
            is DecodedStickerMedia.StaticBitmap -> {
                Image(
                    bitmap = media.bitmap.asImageBitmap(),
                    contentDescription = desc,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize()
                )
            }
            is DecodedStickerMedia.AnimatedWebP -> {
                val hasOnceFile = variant?.files?.once != null
                val repeatOnceDrawable = isOnce && (hasOnceFile || (variant?.durationMs ?: 0) <= 0)
                val renderTag = Triple(media, playRun, repeatOnceDrawable)
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        ImageView(ctx).apply {
                            scaleType = ImageView.ScaleType.FIT_CENTER
                            this.contentDescription = desc
                        }
                    },
                    update = { view ->
                        view.contentDescription = desc
                        val rebuilt = view.tag != renderTag
                        if (rebuilt) {
                            (view.drawable as? Animatable)?.stop()
                            val d = MediaDecoder.createDrawable(media, view.resources, repeatOnce = repeatOnceDrawable)
                            if (isOnce && !hasOnceFile && (variant?.durationMs ?: 0) <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                                (d as? Animatable2)?.registerAnimationCallback(object : Animatable2.AnimationCallback() {
                                    override fun onAnimationEnd(drawable: Drawable?) {
                                        view.post {
                                            if (view.drawable === drawable) {
                                                isPlaying = false
                                            }
                                        }
                                    }
                                })
                            }
                            view.setImageDrawable(d)
                            view.tag = renderTag
                        }
                        val anim = view.drawable as? Animatable
                        if (anim != null) {
                            if (showMotion && (isVisibleOnScreen || isOnce)) {
                                if (rebuilt || (!isOnce && !anim.isRunning)) {
                                    anim.start()
                                }
                            } else {
                                if (anim.isRunning) anim.stop()
                            }
                        }
                    },
                    onRelease = { view ->
                        (view.drawable as? Animatable)?.stop()
                        view.setImageDrawable(null)
                    }
                )
            }
            null -> {
                // Empty placeholder preserving layout size
            }
        }
    }
}

/** Backwards-compatible overload mapping `animate = true -> "best"`, `animate = false -> "off"`. */
@Composable
fun KwayriSticker(
    id: String,
    animate: Boolean,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    contentDescription: String? = null,
    client: KwayriClient? = null,
    onLoad: ((Asset) -> Unit)? = null,
    onError: ((Throwable) -> Unit)? = null
) {
    KwayriSticker(
        id = id,
        modifier = modifier,
        size = size,
        animate = if (animate) KwayriAnimate.BEST else KwayriAnimate.OFF,
        contentDescription = contentDescription,
        client = client,
        onLoad = onLoad,
        onError = onError
    )
}
