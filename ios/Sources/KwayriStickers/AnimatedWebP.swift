import Foundation
import ImageIO
import CoreGraphics

#if canImport(UIKit)
import UIKit

public struct DecodedStickerImage: Sendable {
    public struct Frame: @unchecked Sendable {
        public let image: CGImage
        public let duration: TimeInterval
    }

    public let frames: [Frame]
    public var isAnimated: Bool { frames.count > 1 }
    public var firstFrame: CGImage? { frames.first?.image }
    public var lastFrame: CGImage? { frames.last?.image }

    public static func decode(data: Data, allowAnimation: Bool = true) -> DecodedStickerImage? {
        guard !data.isEmpty,
              let source = CGImageSourceCreateWithData(data as CFData, nil) else {
            return nil
        }
        let count = CGImageSourceGetCount(source)
        guard count > 0 else { return nil }

        if !allowAnimation || count == 1 {
            guard let cg = CGImageSourceCreateImageAtIndex(source, 0, nil) else { return nil }
            return DecodedStickerImage(frames: [Frame(image: cg, duration: 0)])
        }

        var frames: [Frame] = []
        frames.reserveCapacity(count)
        for i in 0..<count {
            guard let cg = CGImageSourceCreateImageAtIndex(source, i, nil) else { continue }
            let dur = frameDuration(source: source, index: i)
            frames.append(Frame(image: cg, duration: dur))
        }
        guard !frames.isEmpty else { return nil }
        return DecodedStickerImage(frames: frames)
    }

    private static func frameDuration(source: CGImageSource, index: Int) -> TimeInterval {
        let defaultDuration: TimeInterval = 0.1
        guard let props = CGImageSourceCopyPropertiesAtIndex(source, index, nil) as? [CFString: Any] else {
            return defaultDuration
        }
        if let webp = props[kCGImagePropertyWebPDictionary] as? [CFString: Any] {
            if let unclamped = webp[kCGImagePropertyWebPUnclampedDelayTime] as? Double, unclamped > 0.011 {
                return unclamped
            }
            if let delay = webp[kCGImagePropertyWebPDelayTime] as? Double, delay > 0.011 {
                return delay
            }
        }
        if let gif = props[kCGImagePropertyGIFDictionary] as? [CFString: Any] {
            if let unclamped = gif[kCGImagePropertyGIFUnclampedDelayTime] as? Double, unclamped > 0.011 {
                return unclamped
            }
            if let delay = gif[kCGImagePropertyGIFDelayTime] as? Double, delay > 0.011 {
                return delay
            }
        }
        return defaultDuration
    }
}

final class AnimatedImageCanvasView: UIView {
    enum PlaybackMode: Equatable {
        case loop
        case onceHoldLastFrame
        case onceReturnToStill(durationMs: Int?)
    }

    private let imageLayer = CALayer()
    private var decoded: DecodedStickerImage?
    private var restingImage: CGImage?
    private var playbackMode: PlaybackMode = .loop
    private var displayLink: CADisplayLink?
    private var currentIndex = 0
    private var frameElapsed: TimeInterval = 0
    private var totalElapsed: TimeInterval = 0
    private var lastTimestamp: CFTimeInterval = 0
    private var shouldAnimate = false
    private var hasFinishedOnce = false
    private var isShowingResting = true
    private var scrollObservations: [NSKeyValueObservation] = []
    private var lastReportedVisible: Bool?

    var onVisibilityChanged: ((Bool) -> Void)?
    var onOnceFinished: (() -> Void)?

    var isPlayingAnimation: Bool {
        displayLink != nil
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        commonInit()
    }

    required init?(coder: NSCoder) {
        super.init(coder: coder)
        commonInit()
    }

    private func commonInit() {
        isUserInteractionEnabled = false
        backgroundColor = .clear
        imageLayer.contentsGravity = .resizeAspect
        imageLayer.contentsScale = UIScreen.main.scale
        layer.addSublayer(imageLayer)
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        imageLayer.frame = bounds
        CATransaction.commit()
        updatePlaybackState()
    }

    override func didMoveToSuperview() {
        super.didMoveToSuperview()
        updateScrollObservers()
        updatePlaybackState()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        lastReportedVisible = nil
        updateScrollObservers()
        updatePlaybackState()
    }

    private func updateScrollObservers() {
        scrollObservations.removeAll()
        guard window != nil else { return }
        var ancestor = superview
        while let current = ancestor {
            if let scrollView = current as? UIScrollView {
                let obs = scrollView.observe(\.contentOffset, options: [.new]) { [weak self] _, _ in
                    self?.updatePlaybackState()
                }
                scrollObservations.append(obs)
            }
            ancestor = current.superview
        }
    }

    override var isHidden: Bool {
        didSet { updatePlaybackState() }
    }

    override var alpha: CGFloat {
        didSet { updatePlaybackState() }
    }

    func setRestingImage(_ image: CGImage?) {
        self.restingImage = image
        if isShowingResting || !shouldAnimate {
            setLayerImage(image ?? decoded?.firstFrame)
        }
    }

    func setImage(
        _ decoded: DecodedStickerImage?,
        animate: Bool,
        mode: PlaybackMode = .loop,
        restingImage: CGImage? = nil
    ) {
        self.decoded = decoded
        if let restingImage {
            self.restingImage = restingImage
        } else if decoded == nil {
            self.restingImage = nil
        }
        self.playbackMode = mode
        self.shouldAnimate = animate
        self.currentIndex = 0
        self.frameElapsed = 0
        self.totalElapsed = 0
        self.lastTimestamp = 0
        self.hasFinishedOnce = false

        if animate, let first = decoded?.firstFrame {
            self.isShowingResting = false
            setLayerImage(first)
        } else {
            self.isShowingResting = true
            setLayerImage(self.restingImage ?? decoded?.firstFrame)
        }
        updatePlaybackState()
    }

    func startOrRestart(mode: PlaybackMode) {
        self.playbackMode = mode
        self.shouldAnimate = true
        self.currentIndex = 0
        self.frameElapsed = 0
        self.totalElapsed = 0
        self.lastTimestamp = 0
        self.hasFinishedOnce = false
        self.isShowingResting = false
        if let first = decoded?.firstFrame {
            setLayerImage(first)
        }
        updatePlaybackState()
    }

    func stopAndShowResting() {
        shouldAnimate = false
        isShowingResting = true
        stopDisplayLink()
        setLayerImage(restingImage ?? decoded?.firstFrame)
    }

    func isEffectivelyVisible() -> Bool {
        guard let window, !isHidden, alpha > 0.01, !bounds.isEmpty else { return false }
        var visibleRect = bounds
        var current: UIView = self
        while let parent = current.superview {
            if parent.isHidden || parent.alpha <= 0.01 { return false }
            visibleRect = current.convert(visibleRect, to: parent)
            if parent.clipsToBounds {
                visibleRect = visibleRect.intersection(parent.bounds)
                if visibleRect.isNull || visibleRect.isEmpty { return false }
            }
            current = parent
        }
        let frameInWindow = current.convert(visibleRect, to: window)
        return !frameInWindow.isNull && !frameInWindow.isEmpty && window.bounds.intersects(frameInWindow)
    }

    func updatePlaybackState() {
        let visible = isEffectivelyVisible()
        if lastReportedVisible != visible {
            lastReportedVisible = visible
            onVisibilityChanged?(visible)
        }

        guard let decoded, decoded.isAnimated, shouldAnimate, !hasFinishedOnce, visible else {
            stopDisplayLink()
            if !visible, playbackMode == .loop, shouldAnimate {
                isShowingResting = true
                setLayerImage(restingImage ?? decoded?.firstFrame)
            }
            return
        }
        if isShowingResting {
            isShowingResting = false
            setLayerImage(decoded.frames[currentIndex].image)
        }
        startDisplayLink()
    }

    private func setLayerImage(_ cg: CGImage?) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        imageLayer.contents = cg
        CATransaction.commit()
    }

    private func startDisplayLink() {
        guard displayLink == nil else { return }
        let link = CADisplayLink(target: self, selector: #selector(step(_:)))
        link.add(to: .main, forMode: .common)
        lastTimestamp = 0
        displayLink = link
    }

    private func stopDisplayLink() {
        displayLink?.invalidate()
        displayLink = nil
        lastTimestamp = 0
    }

    @objc private func step(_ link: CADisplayLink) {
        guard let decoded, decoded.isAnimated, shouldAnimate, !hasFinishedOnce else {
            stopDisplayLink()
            return
        }
        if !isEffectivelyVisible() {
            updatePlaybackState()
            return
        }
        if lastTimestamp == 0 {
            lastTimestamp = link.timestamp
            return
        }
        let dt = link.timestamp - lastTimestamp
        lastTimestamp = link.timestamp
        frameElapsed += dt
        totalElapsed += dt

        let frames = decoded.frames

        switch playbackMode {
        case .loop:
            var frameDuration = frames[currentIndex].duration
            while frameElapsed >= frameDuration && frameDuration > 0 {
                frameElapsed -= frameDuration
                currentIndex = (currentIndex + 1) % frames.count
                frameDuration = frames[currentIndex].duration
            }
            setLayerImage(frames[currentIndex].image)

        case .onceHoldLastFrame:
            var frameDuration = frames[currentIndex].duration
            while frameElapsed >= frameDuration && frameDuration > 0 {
                frameElapsed -= frameDuration
                if currentIndex + 1 >= frames.count {
                    // Finished 1 full playback -> hold the last frame
                    currentIndex = frames.count - 1
                    hasFinishedOnce = true
                    stopDisplayLink()
                    setLayerImage(frames[currentIndex].image)
                    onOnceFinished?()
                    return
                }
                currentIndex += 1
                frameDuration = frames[currentIndex].duration
            }
            setLayerImage(frames[currentIndex].image)

        case .onceReturnToStill(let durationMs):
            if let durMs = durationMs, durMs > 0 {
                let targetSec = Double(durMs) / 1000.0
                if totalElapsed >= targetSec {
                    hasFinishedOnce = true
                    shouldAnimate = false
                    isShowingResting = true
                    stopDisplayLink()
                    setLayerImage(restingImage ?? decoded.firstFrame)
                    onOnceFinished?()
                    return
                }
                var frameDuration = frames[currentIndex].duration
                while frameElapsed >= frameDuration && frameDuration > 0 {
                    frameElapsed -= frameDuration
                    currentIndex = (currentIndex + 1) % frames.count
                    frameDuration = frames[currentIndex].duration
                }
                setLayerImage(frames[currentIndex].image)
            } else {
                var frameDuration = frames[currentIndex].duration
                while frameElapsed >= frameDuration && frameDuration > 0 {
                    frameElapsed -= frameDuration
                    if currentIndex + 1 >= frames.count {
                        hasFinishedOnce = true
                        shouldAnimate = false
                        isShowingResting = true
                        stopDisplayLink()
                        setLayerImage(restingImage ?? decoded.firstFrame)
                        onOnceFinished?()
                        return
                    }
                    currentIndex += 1
                    frameDuration = frames[currentIndex].duration
                }
                setLayerImage(frames[currentIndex].image)
            }
        }
    }

    deinit {
        scrollObservations.removeAll()
        stopDisplayLink()
    }
}
#endif
