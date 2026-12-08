#if canImport(SwiftUI) && canImport(UIKit)
import SwiftUI
import UIKit

private struct KwayriClientEnvironmentKey: EnvironmentKey {
    static let defaultValue: KwayriClient? = nil
}

public extension EnvironmentValues {
    var kwayriClient: KwayriClient? {
        get { self[KwayriClientEnvironmentKey.self] }
        set { self[KwayriClientEnvironmentKey.self] = newValue }
    }
}

public extension View {
    func kwayriClient(_ client: KwayriClient) -> some View {
        environment(\.kwayriClient, client)
    }
}

/// SwiftUI single-sticker component (ASSET.md §6.2).
///
/// - `animate`: `.off` (default, still picture), `.best`, `.random`, or `.variant(id)` (also accepts
///   string literals like `"best"` / `"random"` / `"off"` / `"<variantId>"` and bool literals)
/// - `by`: optional `creatorId` filter
/// - `trigger`: `.visible` (default), `.hover` (pointer hover + tap fallback), or `.press`
/// - `repeat`: `.loop` (default) or `.once` (`1` / `"1"`)
/// - Withdrawn or unavailable variants fall back cleanly to the still picture.
/// - Withdrawn stickers render an empty placeholder + single warning.
public struct KwayriSticker: View {
    private let id: String
    private let size: CGFloat
    private let animate: KwayriAnimate
    private let by: String?
    private let trigger: KwayriTrigger
    private let repeatMode: KwayriRepeat
    private let explicitClient: KwayriClient?
    private let alt: String?
    private let onLoad: ((Asset) -> Void)?
    private let onError: ((Error) -> Void)?

    @Environment(\.kwayriClient) private var envClient

    public init(
        id: String,
        size: CGFloat = 96,
        animate: KwayriAnimate = .off,
        by: String? = nil,
        trigger: KwayriTrigger = .visible,
        repeat repeatMode: KwayriRepeat = .loop,
        alt: String? = nil,
        client: KwayriClient? = nil,
        onLoad: ((Asset) -> Void)? = nil,
        onError: ((Error) -> Void)? = nil
    ) {
        self.id = id
        self.size = size
        self.animate = animate
        self.by = by
        self.trigger = trigger
        self.repeatMode = repeatMode
        self.alt = alt
        self.explicitClient = client
        self.onLoad = onLoad
        self.onError = onError
    }

    public init(
        id: String,
        size: CGFloat = 96,
        animate: String,
        by: String? = nil,
        trigger: KwayriTrigger = .visible,
        repeat repeatMode: KwayriRepeat = .loop,
        alt: String? = nil,
        client: KwayriClient? = nil,
        onLoad: ((Asset) -> Void)? = nil,
        onError: ((Error) -> Void)? = nil
    ) {
        self.init(
            id: id,
            size: size,
            animate: KwayriAnimate(animate),
            by: by,
            trigger: trigger,
            repeat: repeatMode,
            alt: alt,
            client: client,
            onLoad: onLoad,
            onError: onError
        )
    }

    public init(
        id: String,
        size: CGFloat = 96,
        animate: Bool,
        alt: String? = nil,
        client: KwayriClient? = nil,
        onLoad: ((Asset) -> Void)? = nil,
        onError: ((Error) -> Void)? = nil
    ) {
        self.init(
            id: id,
            size: size,
            animate: animate ? .best : .off,
            alt: alt,
            client: client,
            onLoad: onLoad,
            onError: onError
        )
    }

    public var body: some View {
        let activeClient = explicitClient ?? envClient ?? Kwayri.defaultClient
        StickerViewRepresentable(
            id: id,
            animate: animate,
            by: by,
            trigger: trigger,
            repeatMode: repeatMode,
            alt: alt,
            client: activeClient,
            onLoad: onLoad,
            onError: onError
        )
        .frame(width: size, height: size)
    }
}

private struct StickerViewRepresentable: UIViewRepresentable {
    let id: String
    let animate: KwayriAnimate
    let by: String?
    let trigger: KwayriTrigger
    let repeatMode: KwayriRepeat
    let alt: String?
    let client: KwayriClient
    let onLoad: ((Asset) -> Void)?
    let onError: ((Error) -> Void)?

    func makeUIView(context: Context) -> KwayriStickerView {
        let view = KwayriStickerView(frame: .zero)
        view.onLoad = onLoad
        view.onError = onError
        if let alt { view.accessibilityLabel = alt }
        view.setSticker(
            id: id,
            client: client,
            animate: animate,
            by: .some(by),
            trigger: trigger,
            repeat: repeatMode
        )
        return view
    }

    func updateUIView(_ uiView: KwayriStickerView, context: Context) {
        uiView.onLoad = onLoad
        uiView.onError = onError
        if let alt { uiView.accessibilityLabel = alt }
        if uiView.client !== client
            || uiView.stickerId != id
            || uiView.animate != animate
            || uiView.by != by
            || uiView.trigger != trigger
            || uiView.repeatMode != repeatMode {
            uiView.setSticker(
                id: id,
                client: client,
                animate: animate,
                by: .some(by),
                trigger: trigger,
                repeat: repeatMode
            )
        }
    }
}
#endif
