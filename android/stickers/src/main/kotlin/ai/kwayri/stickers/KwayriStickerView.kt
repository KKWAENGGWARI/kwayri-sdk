package ai.kwayri.stickers

import android.content.Context
import android.graphics.Rect
import android.graphics.drawable.Animatable
import android.graphics.drawable.Animatable2
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.view.View
import android.view.ViewTreeObserver
import android.widget.ImageView
import kotlin.math.max

/**
 * Android View displaying a single Kwayri sticker by ID (ASSET.md §6.2).
 *
 * - `animate`: `"off"` (default, still picture) | `"best"` | `"random"` | `"<variantId>"`
 * - `by`: optional creatorId filter
 * - `trigger`: `"visible"` (default) | `"hover"` (treated as `"press"` on Android) | `"press"`
 * - `repeat`: `"loop"` (default) | `"1"` (play once using `files.once` when available, holding last
 *   frame; otherwise plays `files.motion` for `durationMs` and returns to resting still/poster)
 * - Withdrawn or unavailable variants fall back cleanly to the still picture (not an error).
 * - Withdrawn stickers render an empty placeholder and log a single warning line.
 */
class KwayriStickerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val visibleRect = Rect()

    private var loadGeneration = 0
    private var mediaGeneration = 0
    private var unsubscribe: (() -> Unit)? = null
    private var lastWarnedWithdrawnId: String? = null
    private var loadedAsset: Asset? = null
    private var activeVariant: Variant? = null
    private var pickedRandomVariantId: String? = null
    private var lastRandomScope: String? = null

    private var restingMedia: DecodedStickerMedia? = null
    private var restingUrl: String? = null
    private var playingMedia: DecodedStickerMedia? = null
    private var playingUrl: String? = null

    private var isPlaying = false
    private var hasPlayedOnce = false
    private var playRun = 0
    private var displayedRun = -1
    private var displayedUrl: String? = null
    private var displayedPlaying = false

    private var onceTimer: Runnable? = null
    private var scrollListenerAttached = false
    private var ownClickAttached = false
    private var isBoundAsset = false

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        syncPlaybackForVisibility()
    }

    private var _client: KwayriClient? = null
    var client: KwayriClient?
        get() = _client
        set(value) {
            if (_client !== value) {
                _client = value
                isBoundAsset = false
                resubscribe()
                reload()
            }
        }

    private var _stickerId: String? = null
    var stickerId: String?
        get() = _stickerId
        set(value) {
            if (_stickerId != value) {
                _stickerId = value
                isBoundAsset = false
                resetStateForNewTarget()
                reload()
            }
        }

    /**
     * Motion mode: `"off"` (default, still), `"best"`, `"random"`, or a specific `variantId`.
     */
    private var _animate: String = KwayriAnimate.OFF
    var animate: String
        get() = _animate
        set(value) {
            val normalized = KwayriVariants.normalizeAnimate(value)
            if (_animate != normalized) {
                _animate = normalized
                isBoundAsset = false
                resetPlaybackState()
                reload()
            }
        }

    /** Optional creatorId filter when resolving variants. */
    private var _by: String? = null
    var by: String?
        get() = _by
        set(value) {
            if (_by != value) {
                _by = value
                isBoundAsset = false
                resetPlaybackState()
                reload()
            }
        }

    /** When motion plays: `"visible"` (default), `"hover"` (treated as `"press"`), or `"press"`. */
    private var _trigger: String = KwayriTrigger.VISIBLE
    var trigger: String
        get() = _trigger
        set(value) {
            val norm = value.ifBlank { KwayriTrigger.VISIBLE }
            if (_trigger != norm) {
                _trigger = norm
                resetPlaybackState()
                updateClickHandler()
                syncPlaybackForVisibility()
                renderCurrentVisual()
            }
        }

    /** `"loop"` (default) or `"1"` (play once). */
    private var _repeat: String = KwayriRepeat.LOOP
    var repeat: String
        get() = _repeat
        set(value) {
            val norm = if (value == KwayriRepeat.ONCE) KwayriRepeat.ONCE else KwayriRepeat.LOOP
            if (_repeat != norm) {
                _repeat = norm
                resetPlaybackState()
                val asset = loadedAsset
                val activeClient = _client ?: Kwayri.defaultClient(context)
                if (asset != null) {
                    loadVariantAndRestingMedia(asset, activeVariant, activeClient, loadGeneration)
                }
            }
        }

    private fun assignProperties(
        id: String?,
        client: KwayriClient?,
        animate: String,
        by: String?,
        trigger: String,
        repeat: String
    ) {
        _stickerId = id
        _client = client
        _animate = animate
        _by = by
        _trigger = trigger
        _repeat = repeat
    }

    var onLoad: ((Asset) -> Unit)? = null
    var onError: ((Throwable) -> Unit)? = null

    init {
        scaleType = ScaleType.FIT_CENTER
        adjustViewBounds = false
    }

    fun setSticker(
        id: String?,
        client: KwayriClient? = this.client,
        animate: String? = this.animate,
        by: String? = this.by,
        trigger: String = this.trigger,
        repeat: String = this.repeat
    ) {
        val normAnimate = KwayriVariants.normalizeAnimate(animate)
        val normTrigger = trigger.ifBlank { KwayriTrigger.VISIBLE }
        val normRepeat = if (repeat == KwayriRepeat.ONCE) KwayriRepeat.ONCE else KwayriRepeat.LOOP
        val clientChanged = _client !== client
        val idChanged = _stickerId != id
        val variantScopeChanged = idChanged || _animate != normAnimate || _by != by
        val repeatChanged = _repeat != normRepeat
        val triggerChanged = _trigger != normTrigger
        val wasBound = isBoundAsset

        isBoundAsset = false
        assignProperties(id, client, normAnimate, by, normTrigger, normRepeat)

        if (idChanged) {
            resetStateForNewTarget()
        } else if (variantScopeChanged || triggerChanged || repeatChanged) {
            resetPlaybackState()
        }
        if (clientChanged || wasBound) {
            resubscribe()
        }
        updateClickHandler()
        if (idChanged || clientChanged || variantScopeChanged || wasBound || (loadedAsset == null && !id.isNullOrBlank())) {
            reload()
        } else if (repeatChanged && loadedAsset != null) {
            loadVariantAndRestingMedia(loadedAsset!!, activeVariant, _client ?: Kwayri.defaultClient(context), loadGeneration)
        } else if (triggerChanged) {
            syncPlaybackForVisibility()
            renderCurrentVisual()
        }
    }

    /** Backwards-compatible overload mapping `true -> "best"`, `false -> "off"`. */
    fun setSticker(
        id: String?,
        client: KwayriClient? = this.client,
        animate: Boolean
    ) {
        setSticker(
            id = id,
            client = client,
            animate = if (animate) KwayriAnimate.BEST else KwayriAnimate.OFF
        )
    }

    /**
     * Direct binding used by KwayriPickerView to display an already-resolved still Asset immediately
     * without an extra pack JSON or variant round trip or per-cell client subscription.
     */
    internal fun bindAsset(asset: Asset, client: KwayriClient, animate: Boolean = false) {
        val normAnimate = if (animate) KwayriAnimate.BEST else KwayriAnimate.OFF
        val sameVisual = isBoundAsset &&
            _client === client &&
            _stickerId == asset.id &&
            _animate == normAnimate &&
            loadedAsset == asset
        if (sameVisual && (restingMedia != null || playingMedia != null)) return

        isBoundAsset = true
        unsubscribe?.invoke()
        unsubscribe = null
        val targetChanged = _stickerId != asset.id || _client !== client
        assignProperties(
            id = asset.id,
            client = client,
            animate = normAnimate,
            by = null,
            trigger = KwayriTrigger.VISIBLE,
            repeat = KwayriRepeat.LOOP
        )
        if (targetChanged) {
            resetStateForNewTarget()
        } else {
            resetPlaybackState()
        }
        loadedAsset = asset
        activeVariant = null
        updateClickHandler()
        loadVariantAndRestingMedia(asset, null, client, ++loadGeneration)
    }

    /** Starts (or restarts from frame 0) animation playback when a variant is active. */
    fun startPlayback() {
        val variant = activeVariant ?: return
        cancelOnceTimer()
        hasPlayedOnce = true
        playRun += 1
        isPlaying = true
        if (repeat == KwayriRepeat.ONCE && variant.files.once == null) {
            val dur = variant.durationMs
            if (dur != null && dur > 0) {
                val task = Runnable {
                    isPlaying = false
                    renderCurrentVisual()
                }
                onceTimer = task
                mainHandler.postDelayed(task, dur.toLong())
            }
        }
        renderCurrentVisual()
    }

    /** Stops looping playback and returns to the resting still/poster image. */
    fun stopPlayback() {
        if (repeat == KwayriRepeat.ONCE) return
        cancelOnceTimer()
        if (isPlaying) {
            isPlaying = false
            renderCurrentVisual()
        }
    }

    /** Toggles playback (`press`/`hover` trigger behavior). */
    fun togglePlayback() {
        if (isPlaying && repeat != KwayriRepeat.ONCE) {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!isBoundAsset) resubscribe()
        attachScrollListener()
        updateClickHandler()
        syncPlaybackForVisibility()
        if (!isBoundAsset && !_stickerId.isNullOrBlank() && loadedAsset == null) {
            reload()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelOnceTimer()
        detachScrollListener()
        unsubscribe?.invoke()
        unsubscribe = null
        stopDrawableAnimation(drawable)
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        syncPlaybackForVisibility()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        syncPlaybackForVisibility()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val asset = loadedAsset
        val activeClient = client ?: Kwayri.defaultClient(context)
        if (asset != null && (w != oldw || h != oldh) && (w > 0 || h > 0)) {
            val still = pickRestingFile(asset, activeVariant)
            if (still != null && still.url != restingUrl) {
                loadVariantAndRestingMedia(asset, activeVariant, activeClient, loadGeneration)
            }
        }
    }

    private fun effectiveTrigger(): String =
        if (trigger == KwayriTrigger.HOVER) KwayriTrigger.PRESS else trigger

    private fun updateClickHandler() {
        val interactive = activeVariant != null && effectiveTrigger() == KwayriTrigger.PRESS
        if (interactive) {
            isClickable = true
            isFocusable = true
            setOnClickListener { togglePlayback() }
            ownClickAttached = true
        } else if (ownClickAttached) {
            setOnClickListener(null)
            isClickable = false
            isFocusable = false
            ownClickAttached = false
        }
    }

    private fun resetStateForNewTarget() {
        loadedAsset = null
        activeVariant = null
        pickedRandomVariantId = null
        lastRandomScope = null
        restingMedia = null
        restingUrl = null
        playingMedia = null
        playingUrl = null
        resetPlaybackState()
    }

    private fun resetPlaybackState() {
        cancelOnceTimer()
        isPlaying = false
        hasPlayedOnce = false
        playRun = 0
        displayedRun = -1
        displayedUrl = null
        displayedPlaying = false
    }

    private fun cancelOnceTimer() {
        onceTimer?.let { mainHandler.removeCallbacks(it) }
        onceTimer = null
    }

    private fun resubscribe() {
        unsubscribe?.invoke()
        unsubscribe = null
        if (!isAttachedToWindow || isBoundAsset) return
        val activeClient = _client ?: Kwayri.defaultClient(context)
        unsubscribe = activeClient.subscribe { change ->
            if (change != KwayriChange.UPDATE) return@subscribe
            mainHandler.post {
                val id = _stickerId
                if (!isBoundAsset && !id.isNullOrBlank()) {
                    reload()
                }
            }
        }
    }

    private fun reload() {
        val id = stickerId
        val gen = ++loadGeneration
        if (id.isNullOrBlank()) {
            clearRenderedMedia()
            return
        }
        val activeClient = client ?: Kwayri.defaultClient(context)
        if (activeClient.isWithdrawn(id)) {
            handleWithdrawn(activeClient, id)
            return
        }
        val requestedAnimate = animate
        val requestedBy = by
        val randomScope = "$id|$requestedAnimate|${requestedBy ?: ""}"
        if (lastRandomScope != randomScope) {
            lastRandomScope = randomScope
            pickedRandomVariantId = null
        }

        activeClient.executeAsync({
            val asset = activeClient.getSync(id, includeKeywords = false)
            val variants = if (asset != null && !KwayriVariants.isAnimateOff(requestedAnimate)) {
                try {
                    activeClient.variantsSync(asset.id, by = requestedBy)
                } catch (_: Throwable) {
                    emptyList()
                }
            } else {
                emptyList()
            }
            asset to variants
        }) { result ->
            mainHandler.post {
                if (gen != loadGeneration) return@post
                result.fold(
                    onSuccess = { (asset, variants) ->
                        if (asset == null) {
                            clearRenderedMedia()
                            return@fold
                        }
                        val resolvedVariant = resolveComponentVariant(variants, requestedAnimate)
                        val variantChanged = activeVariant?.id != resolvedVariant?.id
                        loadedAsset = asset
                        activeVariant = resolvedVariant
                        if (variantChanged) {
                            resetPlaybackState()
                        }
                        updateClickHandler()
                        if (contentDescription.isNullOrBlank()) {
                            contentDescription = asset.title
                        }
                        loadVariantAndRestingMedia(asset, resolvedVariant, activeClient, gen)
                    },
                    onFailure = { err ->
                        if (err is KwayriException && err.code == KwayriErrorCode.WITHDRAWN) {
                            handleWithdrawn(activeClient, id)
                        } else {
                            clearRenderedMedia()
                            onError?.invoke(err)
                        }
                    }
                )
            }
        }
    }

    private fun resolveComponentVariant(variants: List<Variant>, requestedAnimate: String): Variant? {
        if (KwayriVariants.isAnimateOff(requestedAnimate) || variants.isEmpty()) return null
        val chosenId = if (requestedAnimate == KwayriAnimate.RANDOM) {
            val prev = pickedRandomVariantId
            if (prev != null && variants.any { it.id == prev }) {
                prev
            } else {
                KwayriVariants.chooseVariant(variants, animate = KwayriAnimate.RANDOM).also {
                    pickedRandomVariantId = it
                }
            }
        } else {
            KwayriVariants.chooseVariant(variants, animate = requestedAnimate)
        }
        return if (chosenId != null) variants.firstOrNull { it.id == chosenId } else null
    }

    private fun loadVariantAndRestingMedia(
        asset: Asset,
        variant: Variant?,
        activeClient: KwayriClient,
        gen: Int
    ) {
        val mGen = ++mediaGeneration
        val restingFile = pickRestingFile(asset, variant)
        val motionFile = if (variant != null) KwayriVariants.playFile(variant, repeat = repeat) else null

        if (restingFile == null && motionFile == null) {
            clearRenderedMedia()
            return
        }

        // Load resting media (poster or still)
        if (restingFile != null) {
            val cachedResting = activeClient.getCachedMediaSync(restingFile.url, allowAnimation = false)
            if (cachedResting != null) {
                restingMedia = cachedResting
                restingUrl = restingFile.url
            } else {
                activeClient.executeAsync({ activeClient.loadMediaSync(restingFile.url, allowAnimation = false) }) { res ->
                    mainHandler.post {
                        if (gen != loadGeneration || mGen != mediaGeneration) return@post
                        res.fold(
                            onSuccess = { media ->
                                restingMedia = media
                                restingUrl = restingFile.url
                                renderCurrentVisual()
                                if (motionFile == null && media != null) {
                                    onLoad?.invoke(emitAsset(asset, variant, activeClient))
                                }
                            },
                            onFailure = { err ->
                                if (motionFile == null) {
                                    clearRenderedMedia()
                                    onError?.invoke(err)
                                }
                            }
                        )
                    }
                }
            }
        }

        // Load active animation media when a variant is chosen
        if (motionFile != null) {
            val cachedMotion = activeClient.getCachedMediaSync(motionFile.url, allowAnimation = true)
            if (cachedMotion != null) {
                playingMedia = cachedMotion
                playingUrl = motionFile.url
                syncPlaybackForVisibility()
                renderCurrentVisual()
                onLoad?.invoke(emitAsset(asset, variant, activeClient))
            } else {
                // Show resting image immediately while motion downloads
                renderCurrentVisual()
                activeClient.executeAsync({ activeClient.loadMediaSync(motionFile.url, allowAnimation = true) }) { res ->
                    mainHandler.post {
                        if (gen != loadGeneration || mGen != mediaGeneration) return@post
                        res.fold(
                            onSuccess = { media ->
                                playingMedia = media
                                playingUrl = motionFile.url
                                syncPlaybackForVisibility()
                                renderCurrentVisual()
                                if (media != null) {
                                    onLoad?.invoke(emitAsset(asset, variant, activeClient))
                                }
                            },
                            onFailure = { err ->
                                // Fall back to resting image if available; report error if nothing can draw
                                if (restingMedia == null) {
                                    clearRenderedMedia()
                                    onError?.invoke(err)
                                } else {
                                    isPlaying = false
                                    renderCurrentVisual()
                                }
                            }
                        )
                    }
                }
            }
        } else {
            playingMedia = null
            playingUrl = null
            syncPlaybackForVisibility()
            renderCurrentVisual()
            if (restingMedia != null) {
                onLoad?.invoke(emitAsset(asset, null, activeClient))
            }
        }
    }

    private fun emitAsset(asset: Asset, variant: Variant?, activeClient: KwayriClient): Asset {
        return if (variant != null) KwayriVariants.withVariant(asset, variant, activeClient.site) else asset
    }

    private fun pickRestingFile(asset: Asset, variant: Variant?): AssetFile? {
        variant?.files?.poster?.let { return it }
        val density = (resources?.displayMetrics?.density?.toDouble() ?: 1.0).coerceAtLeast(1.0)
        val px = max(width, height).takeIf { it > 0 }
            ?: max(layoutParams?.width ?: 0, layoutParams?.height ?: 0).takeIf { it > 0 }
        val logicalDp = if (px != null) px / density else 96.0
        return ToAsset.pickFile(asset, size = logicalDp, scale = density, animate = false)
    }

    private fun isViewVisibleOnScreen(): Boolean {
        return isAttachedToWindow &&
            isShown &&
            windowVisibility == VISIBLE &&
            getGlobalVisibleRect(visibleRect)
    }

    private fun syncPlaybackForVisibility() {
        val variant = activeVariant
        if (variant == null) {
            if (isPlaying) {
                cancelOnceTimer()
                isPlaying = false
                renderCurrentVisual()
            }
            return
        }
        val visible = isViewVisibleOnScreen()
        if (effectiveTrigger() == KwayriTrigger.VISIBLE) {
            if (visible) {
                if (!(repeat == KwayriRepeat.ONCE && hasPlayedOnce) && !isPlaying) {
                    startPlayback()
                }
            } else {
                stopPlayback()
            }
        } else if (!visible && repeat != KwayriRepeat.ONCE) {
            stopPlayback()
        }
    }

    private fun renderCurrentVisual() {
        val variant = activeVariant
        val showMotion = isPlaying && variant != null && playingMedia != null
        val targetMedia = if (showMotion) playingMedia else restingMedia
        val targetUrl = if (showMotion) playingUrl else restingUrl

        if (targetMedia == null) {
            if (drawable != null) {
                stopDrawableAnimation(drawable)
                setImageDrawable(null)
            }
            displayedUrl = null
            displayedPlaying = false
            return
        }

        val needsRebuild = displayedPlaying != showMotion ||
            displayedUrl != targetUrl ||
            (showMotion && displayedRun != playRun) ||
            drawable == null

        if (needsRebuild) {
            stopDrawableAnimation(drawable)
            val isOnceMode = showMotion && repeat == KwayriRepeat.ONCE
            val hasOnceFile = variant?.files?.once != null
            val repeatOnceDrawable = isOnceMode && (hasOnceFile || (variant?.durationMs ?: 0) <= 0)
            val nextDrawable = MediaDecoder.createDrawable(targetMedia, resources, repeatOnce = repeatOnceDrawable)
            if (isOnceMode && !hasOnceFile && (variant?.durationMs ?: 0) <= 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                (nextDrawable as? Animatable2)?.registerAnimationCallback(object : Animatable2.AnimationCallback() {
                    override fun onAnimationEnd(d: Drawable?) {
                        mainHandler.post {
                            if (drawable === d && isPlaying) {
                                isPlaying = false
                                renderCurrentVisual()
                            }
                        }
                    }
                })
            }
            setImageDrawable(nextDrawable)
            displayedUrl = targetUrl
            displayedPlaying = showMotion
            displayedRun = playRun
        }

        val anim = drawable as? Animatable
        if (anim != null) {
            if (showMotion) {
                if (needsRebuild || (repeat != KwayriRepeat.ONCE && !anim.isRunning)) {
                    anim.start()
                }
            } else {
                if (anim.isRunning) anim.stop()
            }
        }
    }

    private fun handleWithdrawn(activeClient: KwayriClient, id: String) {
        clearRenderedMedia()
        if (lastWarnedWithdrawnId != id) {
            lastWarnedWithdrawnId = id
            activeClient.logWithdrawnWarning(id)
        }
    }

    private fun clearRenderedMedia() {
        cancelOnceTimer()
        stopDrawableAnimation(drawable)
        loadedAsset = null
        activeVariant = null
        restingMedia = null
        restingUrl = null
        playingMedia = null
        playingUrl = null
        isPlaying = false
        displayedUrl = null
        displayedPlaying = false
        setImageDrawable(null)
        updateClickHandler()
    }

    private fun stopDrawableAnimation(d: Drawable?) {
        val anim = d as? Animatable ?: return
        if (anim.isRunning) anim.stop()
    }

    private fun attachScrollListener() {
        if (scrollListenerAttached) return
        val vto = viewTreeObserver
        if (vto.isAlive) {
            vto.addOnScrollChangedListener(scrollListener)
            scrollListenerAttached = true
        }
    }

    private fun detachScrollListener() {
        if (!scrollListenerAttached) return
        val vto = viewTreeObserver
        if (vto.isAlive) {
            vto.removeOnScrollChangedListener(scrollListener)
        }
        scrollListenerAttached = false
    }
}
