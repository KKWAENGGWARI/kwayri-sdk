#if canImport(SwiftUI) && canImport(UIKit)
import SwiftUI
import UIKit

/// SwiftUI horizontal motion picker for one sticker (ASSET.md §6.3).
///
/// - First cell: still sticker image (`variantId == nil`, accessibility label = `still`)
/// - Following cells: published variants in best order playing live (`files.motion`),
///   accessibility label = `animationBy` (`@handle` or `creatorId`)
/// - If 0 variants exist, displays only the still cell.
/// - Selected cell shows an accent border + top-right checkmark badge.
public struct KwayriVariantPicker: View {
    private struct CellItem: Identifiable {
        let variantId: String?
        let url: String
        let label: String
        let animated: Bool
        var id: String { variantId ?? "__still__" }
    }

    private static let accentColor = Color(red: 0.239, green: 0.302, blue: 0.961)
    private static let cellBgColor = Color(red: 0.957, green: 0.961, blue: 0.973)

    private let id: String
    private let onSelect: (VariantSelection) -> Void
    private let value: String?
    private let by: String?
    private let langOverride: String?
    private let size: CGFloat
    private let explicitClient: KwayriClient?

    @Environment(\.kwayriClient) private var envClient
    @State private var items: [CellItem] = []
    @State private var selectedVariantId: String?
    @State private var revision: Int = 0
    @State private var unsubscribe: (@Sendable () -> Void)?

    public init(
        id: String,
        onSelect: @escaping (VariantSelection) -> Void,
        value: String? = nil,
        by: String? = nil,
        lang: String? = nil,
        size: CGFloat = 64,
        client: KwayriClient? = nil
    ) {
        self.id = id
        self.onSelect = onSelect
        self.value = value
        self.by = by
        self.langOverride = lang
        self.size = size
        self.explicitClient = client
        self._selectedVariantId = State(initialValue: value)
    }

    private var activeClient: KwayriClient {
        explicitClient ?? envClient ?? Kwayri.defaultClient
    }

    private var effectiveLang: String {
        langOverride ?? activeClient.lang
    }

    public var body: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(spacing: 8) {
                ForEach(items) { item in
                    let isSelected = selectedVariantId == item.variantId
                    Button {
                        selectedVariantId = item.variantId
                        let c = activeClient
                        c.signal(
                            item.variantId != nil ? TelemetrySignalType.variantPick : TelemetrySignalType.pick,
                            data: TelemetrySignalData(
                                stickerId: id,
                                variantId: item.variantId,
                                packId: ToAsset.packOfSticker(id),
                                lang: c.lang
                            )
                        )
                        onSelect(VariantSelection(stickerId: id, variantId: item.variantId))
                    } label: {
                        ZStack(alignment: .topTrailing) {
                            VariantCellCanvas(url: item.url, animated: item.animated, client: activeClient)
                                .padding(4)
                                .frame(width: size, height: size)
                                .background(Self.cellBgColor)
                                .overlay(
                                    RoundedRectangle(cornerRadius: 14)
                                        .stroke(isSelected ? Self.accentColor : Color.clear, lineWidth: 2)
                                )
                                .cornerRadius(14)

                            if isSelected {
                                Text("✓")
                                    .font(.system(size: 10, weight: .bold))
                                    .foregroundColor(.white)
                                    .frame(width: 16, height: 16)
                                    .background(Self.accentColor)
                                    .clipShape(Circle())
                                    .padding(3)
                            }
                        }
                    }
                    .buttonStyle(.plain)
                    .accessibilityLabel(item.label)
                    .accessibilityIdentifier("kwayri-variant-\(item.variantId ?? "still")")
                    .accessibilityAddTraits(isSelected ? .isSelected : [])
                }
            }
            .padding(4)
        }
        .onChange(of: value) { newValue in
            selectedVariantId = newValue
        }
        .onAppear {
            selectedVariantId = value
            if unsubscribe == nil {
                unsubscribe = activeClient.subscribe { change in
                    guard change == .update else { return }
                    Task { @MainActor in
                        revision += 1
                    }
                }
            }
        }
        .onDisappear {
            unsubscribe?()
            unsubscribe = nil
        }
        .task(id: "\(id)|\(by ?? "")|\(effectiveLang)|\(revision)") {
            await loadItems()
        }
    }

    private func loadItems() async {
        guard !id.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            items = []
            return
        }
        let c = activeClient
        let strings = PickerStrings(lang: effectiveLang)
        guard let asset = try? await c.draw(id) else {
            items = []
            return
        }
        let variants = await c.variants(asset.id, by: by)
        let scale = Double(UIScreen.main.scale)
        var built: [CellItem] = []
        if let still = ToAsset.pickFile(asset: asset, size: Double(size), scale: scale, animate: false) {
            built.append(CellItem(variantId: nil, url: still.url, label: strings.still, animated: false))
        }
        for v in variants {
            guard let motionURL = v.files.motion?.url else { continue }
            built.append(CellItem(variantId: v.id, url: motionURL, label: strings.variantLabel(v), animated: true))
        }
        items = built
    }
}

private struct VariantCellCanvas: UIViewRepresentable {
    let url: String
    let animated: Bool
    let client: KwayriClient

    final class Coordinator {
        var loadedURL: String?
        var loadTask: Task<Void, Never>?
        deinit { loadTask?.cancel() }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> AnimatedImageCanvasView {
        let view = AnimatedImageCanvasView(frame: .zero)
        load(into: view, coordinator: context.coordinator)
        return view
    }

    func updateUIView(_ uiView: AnimatedImageCanvasView, context: Context) {
        if context.coordinator.loadedURL != url {
            load(into: uiView, coordinator: context.coordinator)
        }
    }

    private func load(into view: AnimatedImageCanvasView, coordinator: Coordinator) {
        coordinator.loadTask?.cancel()
        coordinator.loadedURL = url
        let targetURL = url
        let allowAnim = animated
        let c = client
        coordinator.loadTask = Task.detached(priority: .userInitiated) {
            guard let data = try? await c.loadMediaData(url: targetURL) else { return }
            guard !Task.isCancelled else { return }
            guard let decoded = DecodedStickerImage.decode(data: data, allowAnimation: allowAnim) else { return }
            guard !Task.isCancelled else { return }
            await MainActor.run {
                guard !Task.isCancelled, coordinator.loadedURL == targetURL else { return }
                view.setImage(decoded, animate: allowAnim, mode: .loop, restingImage: decoded.firstFrame)
            }
        }
    }
}
#endif
