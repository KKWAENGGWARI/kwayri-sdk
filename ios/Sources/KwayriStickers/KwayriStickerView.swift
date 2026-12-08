#if canImport(UIKit)
import UIKit

/// UIKit view displaying a single Kwayri sticker by ID (ASSET.md §6.2).
///
/// - `animate`: `.off` (default, still picture), `.best`, `.random`, or `.variant(id)` (also accepts string/bool literals)
/// - `by`: optional `creatorId` filter
/// - `trigger`: `.visible` (default), `.hover` (pointer hover + tap fallback on touch), or `.press`
/// - `repeat`: `.loop` (default) or `.once` (`1` / `"1"`) — uses `files.once` (holding last frame)
///   when available, else plays `files.motion` for `durationMs` and returns to resting still/poster
/// - Withdrawn or unavailable variants fall back cleanly to the still picture (not an error).
/// - Withdrawn stickers render an empty placeholder and log a single warning line.
public final class KwayriStickerView: UIView {
    private let canvas = AnimatedImageCanvasView()
    private var loadTask: Task<Void, Never>?
    private var loadGeneration: Int = 0
    private var suppressObservers = false
    private var unsubscribe: (@Sendable () -> Void)?
    private var loadedAsset: Asset?
    private var activeVariant: Variant?
    private var pickedRandomVariantId: String?
    private var lastRandomScope: String?
    private var restingImage: CGImage?
    private var restingURL: String?
    private var playingDecoded: DecodedStickerImage?
    private var playingURL: String?
    private var hasPlayedOnce = false
    private var isPlayingState = false
    private var lastWarnedWithdrawnId: String?

    private lazy var tapRecognizer = UITapGestureRecognizer(target: self, action: #selector(handleTap))
    private lazy var hoverRecognizer = UIHoverGestureRecognizer(target: self, action: #selector(handleHover(_:)))

    public var client: KwayriClient? {
        didSet {
            if !suppressObservers && client !== oldValue {
                resubscribe()
                reload()
            }
        }
    }

    public var stickerId: String? {
        didSet {
            if !suppressObservers && stickerId != oldValue {
                resetTargetState()
                reload()
            }
        }
    }

    public var animate: KwayriAnimate = .off {
        didSet {
            if !suppressObservers && animate != oldValue {
                resetPlaybackState()
                reload()
            }
        }
    }

    public var by: String? {
        didSet {
            if !suppressObservers && by != oldValue {
                resetPlaybackState()
                reload()
            }
        }
    }

    public var trigger: KwayriTrigger = .visible {
        didSet {
            if !suppressObservers && trigger != oldValue {
                resetPlaybackState()
                updateGestureRecognizers()
                applyCurrentPlayback()
            }
        }
    }

    public var repeatMode: KwayriRepeat = .loop {
        didSet {
            if !suppressObservers && repeatMode != oldValue {
                resetPlaybackState()
                reload()
            }
        }
    }

    public var onLoad: ((Asset) -> Void)?
    public var onError: ((Error) -> Void)?

    public override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    public required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    public convenience init(
        id: String,
        client: KwayriClient? = nil,
        animate: KwayriAnimate = .off,
        by: String? = nil,
        trigger: KwayriTrigger = .visible,
        repeat repeatMode: KwayriRepeat = .loop
    ) {
        self.init(frame: .zero)
        setSticker(id: id, client: client, animate: animate, by: .some(by), trigger: trigger, repeat: repeatMode)
    }

    private func commonInit() {
        backgroundColor = .clear
        isAccessibilityElement = true
        accessibilityTraits = .image
        addSubview(canvas)
        canvas.translatesAutoresizingMaskIntoConstraints = false
        NSLayoutConstraint.activate([
            canvas.leadingAnchor.constraint(equalTo: leadingAnchor),
            canvas.trailingAnchor.constraint(equalTo: trailingAnchor),
            canvas.topAnchor.constraint(equalTo: topAnchor),
            canvas.bottomAnchor.constraint(equalTo: bottomAnchor)
        ])
        canvas.onVisibilityChanged = { [weak self] visible in
            self?.handleVisibilityChanged(visible)
        }
        canvas.onOnceFinished = { [weak self] in
            guard let self else { return }
            if self.activeVariant?.files.once == nil {
                self.isPlayingState = false
            }
        }
        addGestureRecognizer(tapRecognizer)
        addGestureRecognizer(hoverRecognizer)
        updateGestureRecognizers()
    }

    public func setSticker(
        id: String?,
        client: KwayriClient? = nil,
        animate: KwayriAnimate? = nil,
        by: String?? = nil,
        trigger: KwayriTrigger? = nil,
        repeat repeatMode: KwayriRepeat? = nil
    ) {
        let prevClient = self.client
        let prevId = self.stickerId
        let prevAnimate = self.animate
        let prevBy = self.by
        let prevTrigger = self.trigger
        let prevRepeat = self.repeatMode

        suppressObservers = true
        if let client { self.client = client }
        if let animate { self.animate = animate }
        if let by { self.by = by }
        if let trigger { self.trigger = trigger }
        if let repeatMode { self.repeatMode = repeatMode }
        self.stickerId = id
        suppressObservers = false

        let clientChanged = prevClient !== self.client
        let idChanged = prevId != self.stickerId
        let playbackChanged = prevAnimate != self.animate || prevBy != self.by || prevTrigger != self.trigger || prevRepeat != self.repeatMode

        if idChanged {
            resetTargetState()
        } else if playbackChanged {
            resetPlaybackState()
        }
        if clientChanged {
            resubscribe()
        }
        updateGestureRecognizers()
        if idChanged || clientChanged || prevAnimate != self.animate || prevBy != self.by || prevRepeat != self.repeatMode || (loadedAsset == nil && !(id?.isEmpty ?? true)) {
            reload()
        } else if prevTrigger != self.trigger {
            applyCurrentPlayback()
        }
    }

    /// Backwards-compatible overload mapping `true -> .best`, `false -> .off`.
    public func setSticker(id: String?, client: KwayriClient? = nil, animate: Bool) {
        setSticker(id: id, client: client, animate: animate ? .best : .off)
    }

    /// Starts (or restarts from frame 0) animation playback when a variant is active.
    public func startPlayback() {
        guard let variant = activeVariant, playingDecoded != nil else { return }
        hasPlayedOnce = true
        isPlayingState = true
        canvas.startOrRestart(mode: playbackModeFor(variant))
    }

    /// Stops looping playback and returns to the resting still/poster image.
    public func stopPlayback() {
        if repeatMode.isOnce { return }
        isPlayingState = false
        canvas.stopAndShowResting()
    }

    /// Toggles playback (for `.press` / touch `.hover` interaction).
    public func togglePlayback() {
        if isPlayingState && !repeatMode.isOnce {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    public override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            resubscribe()
            if loadedAsset == nil, let id = stickerId, !id.isEmpty {
                reload()
            }
        } else {
            unsubscribe?()
            unsubscribe = nil
        }
        canvas.updatePlaybackState()
    }

    public override func layoutSubviews() {
        super.layoutSubviews()
        if let asset = loadedAsset, !bounds.isEmpty, activeVariant?.files.poster == nil {
            let file = pickStillFile(asset)
            if let file, file.url != restingURL {
                reload()
            }
        }
    }

    @objc private func handleTap() {
        guard activeVariant != nil, trigger == .press || trigger == .hover else { return }
        togglePlayback()
    }

    @objc private func handleHover(_ gesture: UIHoverGestureRecognizer) {
        guard activeVariant != nil, trigger == .hover else { return }
        switch gesture.state {
        case .began:
            startPlayback()
        case .ended, .cancelled:
            stopPlayback()
        default:
            break
        }
    }

    private func updateGestureRecognizers() {
        let interactive = activeVariant != nil && (trigger == .press || trigger == .hover)
        isUserInteractionEnabled = interactive
        tapRecognizer.isEnabled = interactive
        hoverRecognizer.isEnabled = activeVariant != nil && trigger == .hover
        accessibilityTraits = interactive ? [.image, .button] : .image
    }

    private func handleVisibilityChanged(_ visible: Bool) {
        guard let variant = activeVariant, playingDecoded != nil else { return }
        if trigger == .visible {
            if visible {
                if !(repeatMode.isOnce && hasPlayedOnce) && !isPlayingState {
                    hasPlayedOnce = true
                    isPlayingState = true
                    canvas.startOrRestart(mode: playbackModeFor(variant))
                }
            } else if !repeatMode.isOnce && isPlayingState {
                isPlayingState = false
                canvas.stopAndShowResting()
            }
        } else if !visible && !repeatMode.isOnce && isPlayingState {
            isPlayingState = false
            canvas.stopAndShowResting()
        }
    }

    private func playbackModeFor(_ variant: Variant) -> AnimatedImageCanvasView.PlaybackMode {
        if !repeatMode.isOnce {
            return .loop
        }
        if variant.files.once != nil {
            return .onceHoldLastFrame
        }
        return .onceReturnToStill(durationMs: variant.durationMs)
    }

    private func applyCurrentPlayback() {
        guard let variant = activeVariant, let decoded = playingDecoded else {
            canvas.setImage(nil, animate: false, restingImage: restingImage)
            canvas.setRestingImage(restingImage)
            return
        }
        let mode = playbackModeFor(variant)
        if trigger == .visible && canvas.isEffectivelyVisible() {
            hasPlayedOnce = true
            isPlayingState = true
            canvas.setImage(decoded, animate: true, mode: mode, restingImage: restingImage)
        } else {
            isPlayingState = false
            canvas.setImage(decoded, animate: false, mode: mode, restingImage: restingImage)
        }
    }

    private func resetTargetState() {
        loadedAsset = nil
        activeVariant = nil
        pickedRandomVariantId = nil
        lastRandomScope = nil
        restingImage = nil
        restingURL = nil
        playingDecoded = nil
        playingURL = nil
        resetPlaybackState()
    }

    private func resetPlaybackState() {
        hasPlayedOnce = false
        isPlayingState = false
    }

    private func activeClient() -> KwayriClient {
        client ?? Kwayri.defaultClient
    }

    private func resubscribe() {
        unsubscribe?()
        unsubscribe = nil
        guard window != nil else { return }
        let c = activeClient()
        unsubscribe = c.subscribe { [weak self] change in
            guard change == .update else { return }
            Task { @MainActor [weak self] in
                self?.reload()
            }
        }
    }

    public func reload() {
        loadTask?.cancel()
        loadGeneration &+= 1
        let gen = loadGeneration
        guard let id = stickerId, !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            clearMedia()
            return
        }
        let c = activeClient()
        if c.isWithdrawn(id) {
            handleWithdrawn(c, id: id)
            return
        }

        let requestedAnimate = self.animate
        let requestedBy = self.by
        let requestedRepeat = self.repeatMode
        let logicalSize = max(bounds.width, bounds.height)
        let scale = Double(window?.screen.scale ?? UIScreen.main.scale)
        let randomScope = "\(id)|\(requestedAnimate.rawValue)|\(requestedBy ?? "")"
        if lastRandomScope != randomScope {
            lastRandomScope = randomScope
            pickedRandomVariantId = nil
        }
        let existingRandomPick = pickedRandomVariantId

        loadTask = Task { [weak self] in
            guard let self else { return }
            do {
                guard let asset = try await c.draw(id) else {
                    await MainActor.run {
                        guard !Task.isCancelled, self.loadGeneration == gen else { return }
                        self.clearMedia()
                    }
                    return
                }
                if Task.isCancelled { return }

                // Resolve variant only when animate != .off (CACHE.md §10)
                var resolvedVariant: Variant? = nil
                var updatedRandomPick = existingRandomPick
                if !requestedAnimate.isOff {
                    let list = await c.variants(asset.id, by: requestedBy)
                    if Task.isCancelled { return }
                    let chosenId: String?
                    if case .random = requestedAnimate {
                        if let prev = existingRandomPick, list.contains(where: { $0.id == prev }) {
                            chosenId = prev
                        } else {
                            let next = KwayriVariants.chooseVariant(list, animate: .random)
                            updatedRandomPick = next
                            chosenId = next
                        }
                    } else {
                        chosenId = KwayriVariants.chooseVariant(list, animate: requestedAnimate)
                    }
                    if let chosenId {
                        resolvedVariant = list.first(where: { $0.id == chosenId })
                    }
                }

                // Resting image: poster if present, else size-matched still
                let sizeParam: Double? = logicalSize > 0 ? Double(logicalSize) : 96.0
                let restingFile = resolvedVariant?.files.poster
                    ?? ToAsset.pickFile(asset: asset, size: sizeParam, scale: scale, animate: false)
                let motionFile = KwayriVariants.playFile(resolvedVariant, repeat: requestedRepeat)

                var restingCG: CGImage? = nil
                if let rFile = restingFile,
                   let rData = try? await c.loadMediaData(url: rFile.url),
                   let rDecoded = DecodedStickerImage.decode(data: rData, allowAnimation: false) {
                    restingCG = rDecoded.firstFrame
                }
                if Task.isCancelled { return }

                var motionDecoded: DecodedStickerImage? = nil
                if let mFile = motionFile {
                    if let mData = try? await c.loadMediaData(url: mFile.url) {
                        motionDecoded = DecodedStickerImage.decode(data: mData, allowAnimation: true)
                    }
                }
                if Task.isCancelled { return }

                if restingCG == nil && motionDecoded == nil {
                    throw KwayriError.network("Failed to load sticker media for \(id)")
                }

                let finalAsset = resolvedVariant != nil
                    ? KwayriVariants.withVariant(asset, resolvedVariant, site: c.site)
                    : asset
                let finalVariant = resolvedVariant
                let finalRandomPick = updatedRandomPick
                let finalRestingURL = restingFile?.url
                let finalPlayingURL = motionFile?.url
                let finalRestingCG = restingCG
                let finalMotionDecoded = motionDecoded

                await MainActor.run {
                    guard !Task.isCancelled, self.loadGeneration == gen else { return }
                    let variantChanged = self.activeVariant?.id != finalVariant?.id
                    self.loadedAsset = asset
                    self.activeVariant = finalVariant
                    self.pickedRandomVariantId = finalRandomPick
                    self.restingImage = finalRestingCG
                    self.restingURL = finalRestingURL
                    self.playingDecoded = finalMotionDecoded
                    self.playingURL = finalPlayingURL
                    if variantChanged {
                        self.resetPlaybackState()
                    }
                    self.updateGestureRecognizers()
                    if self.accessibilityLabel == nil || self.accessibilityLabel?.isEmpty == true {
                        self.accessibilityLabel = asset.title
                    }
                    self.applyCurrentPlayback()
                    self.onLoad?(finalAsset)
                }
            } catch KwayriError.withdrawn {
                await MainActor.run {
                    guard !Task.isCancelled, self.loadGeneration == gen else { return }
                    self.handleWithdrawn(c, id: id)
                }
            } catch {
                if Task.isCancelled { return }
                await MainActor.run {
                    guard !Task.isCancelled, self.loadGeneration == gen else { return }
                    self.clearMedia()
                    self.onError?(error)
                }
            }
        }
    }

    private func pickStillFile(_ asset: Asset) -> AssetFile? {
        let logical = max(bounds.width, bounds.height)
        let sizeParam: Double? = logical > 0 ? Double(logical) : 96.0
        let scale = Double(window?.screen.scale ?? UIScreen.main.scale)
        return ToAsset.pickFile(asset: asset, size: sizeParam, scale: scale, animate: false)
    }

    private func handleWithdrawn(_ c: KwayriClient, id: String) {
        clearMedia()
        if lastWarnedWithdrawnId != id {
            lastWarnedWithdrawnId = id
            c.logWithdrawnWarning(id)
        }
    }

    private func clearMedia() {
        loadedAsset = nil
        activeVariant = nil
        restingImage = nil
        restingURL = nil
        playingDecoded = nil
        playingURL = nil
        isPlayingState = false
        canvas.setImage(nil, animate: false, restingImage: nil)
        updateGestureRecognizers()
    }

    deinit {
        loadTask?.cancel()
        unsubscribe?()
    }
}
#endif
