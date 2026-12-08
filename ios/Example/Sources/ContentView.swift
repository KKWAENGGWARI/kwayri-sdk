import SwiftUI
import UIKit
import KwayriStickers

struct ContentView: View {
    let client: KwayriClient

    @State private var mode: String = "swiftui"
    @State private var repeatMode: KwayriRepeat = .once
    @State private var triggerMode: KwayriTrigger = .visible
    @State private var selectedId: String?
    @State private var selectedVariantId: String?
    @State private var attributionText: String?
    @State private var statusText: String = "Pick a sticker"
    @State private var langChoice: String? = nil
    @State private var pickerLangOverride: String? = nil

    private let lastStickerKey = "kwayri_example_last_sticker_id"
    private let lastVariantKey = "kwayri_example_last_variant_id"

    init(client: KwayriClient) {
        self.client = client
        let saved = UserDefaults.standard.string(forKey: "kwayri_example_last_sticker_id")
        let savedVar = UserDefaults.standard.string(forKey: "kwayri_example_last_variant_id")
        _selectedId = State(initialValue: saved)
        _selectedVariantId = State(initialValue: savedVar)
        _statusText = State(initialValue: saved.map { "Loading \($0) (\(savedVar ?? "still"))" } ?? "Pick a sticker")
    }

    var body: some View {
        VStack(spacing: 0) {
            // Top bar
            HStack {
                Text("Kwayri")
                    .font(.system(size: 17, weight: .bold))
                    .foregroundColor(Color(red: 0.07, green: 0.09, blue: 0.15))
                Spacer()
                HStack(spacing: 4) {
                    // Language in place (client.setLang) — nil follows the device languages.
                    modePill("Auto", selected: langChoice == nil) { langChoice = nil; client.setLang(nil) }
                    modePill("KO", selected: langChoice == "ko") { langChoice = "ko"; client.setLang("ko") }
                    modePill("EN", selected: langChoice == "en") { langChoice = "en"; client.setLang("en") }
                    modePill("P:KO", selected: pickerLangOverride == "ko") {
                        pickerLangOverride = pickerLangOverride == "ko" ? nil : "ko"
                    }
                    modePill("UI", selected: mode == "swiftui") { mode = "swiftui" }
                    modePill("Kit", selected: mode == "uikit") { mode = "uikit" }
                    modePill("Scr", selected: mode == "scroll") { mode = "scroll" }
                }
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .background(Color.white)

            if mode == "scroll" {
                ScrollView(.vertical) {
                    VStack(spacing: 24) {
                        Text("Scroll down to hide, then scroll back up")
                            .font(.system(size: 13, weight: .medium))
                            .foregroundColor(Color(red: 0.22, green: 0.25, blue: 0.32))
                            .padding(.top, 16)
                        KwayriSticker(
                            id: selectedId ?? "baejjangsun-01-01",
                            size: 180,
                            animate: selectedVariantId.map { .variant($0) } ?? .best,
                            trigger: .visible,
                            repeat: .loop,
                            client: client,
                            onLoad: { asset in
                                attributionText = asset.attribution.text
                                statusText = "Scroll stage: \(asset.id) [\(asset.variant?.id ?? "still")]"
                            }
                        )
                        .accessibilityIdentifier("scroll_animated_sticker")
                        Text(statusText)
                            .font(.system(size: 12))
                            .foregroundColor(Color(red: 0.42, green: 0.45, blue: 0.50))
                        Spacer().frame(height: 900)
                        Text("Bottom marker")
                            .font(.system(size: 16, weight: .bold))
                            .foregroundColor(Color(red: 0.07, green: 0.09, blue: 0.15))
                            .padding(.bottom, 60)
                    }
                    .frame(maxWidth: .infinity)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            } else {
            // Selected sticker stage + Variant picker
            VStack(spacing: 6) {
                ZStack {
                    if let id = selectedId {
                        let animateMode = KwayriAnimate(selectedVariantId)
                        if mode == "swiftui" {
                            KwayriSticker(
                                id: id,
                                size: 120,
                                animate: animateMode,
                                trigger: triggerMode,
                                repeat: repeatMode,
                                client: client,
                                onLoad: { asset in
                                    attributionText = asset.attribution.text
                                    let vLabel = asset.variant?.id ?? "still"
                                    statusText = "Loaded: \(asset.id) [\(vLabel) · repeat=\(repeatMode.rawValue)]"
                                },
                                onError: { err in
                                    statusText = "Error: \(err.localizedDescription)"
                                }
                            )
                            .accessibilityIdentifier("stage_sticker")
                        } else {
                            UIKitStickerHost(
                                id: id,
                                animate: animateMode,
                                trigger: triggerMode,
                                repeatMode: repeatMode,
                                client: client,
                                onLoad: { asset in
                                    attributionText = asset.attribution.text
                                    let vLabel = asset.variant?.id ?? "still"
                                    statusText = "Loaded (UIKit): \(asset.id) [\(vLabel) · repeat=\(repeatMode.rawValue)]"
                                },
                                onError: { err in
                                    statusText = "Error (UIKit): \(err.localizedDescription)"
                                }
                            )
                            .frame(width: 120, height: 120)
                            .accessibilityIdentifier("stage_sticker")
                        }
                    } else {
                        Text("—")
                            .font(.system(size: 28))
                            .foregroundColor(Color(red: 0.61, green: 0.64, blue: 0.69))
                    }
                }
                .frame(maxWidth: .infinity)
                .frame(height: 128)

                // Playback controls
                HStack(spacing: 6) {
                    modePill("Once", selected: repeatMode == .once) { repeatMode = .once }
                    modePill("Loop", selected: repeatMode == .loop) { repeatMode = .loop }
                    modePill("Visible", selected: triggerMode == .visible) { triggerMode = .visible }
                    modePill("Press", selected: triggerMode == .press) { triggerMode = .press }
                    if let id = selectedId {
                        modePill("Random", selected: false) {
                            Task {
                                let resolved = await client.resolveVariant(
                                    id,
                                    animate: .random,
                                    previousVariantId: selectedVariantId
                                )
                                await MainActor.run {
                                    selectedVariantId = resolved
                                    statusText = "Resolved random: \(resolved ?? "still")"
                                    persistSelection(id: id, variantId: resolved)
                                }
                            }
                        }
                    }
                }

                // Motion picker row (SwiftUI or UIKit)
                if let id = selectedId {
                    if mode == "swiftui" {
                        KwayriVariantPicker(
                            id: id,
                            onSelect: { sel in
                                selectedVariantId = sel.variantId
                                statusText = "Variant: \(sel.variantId ?? "still") · repeat=\(repeatMode.rawValue)"
                                persistSelection(id: sel.stickerId, variantId: sel.variantId)
                            },
                            value: selectedVariantId,
                            client: client
                        )
                        .frame(height: 72)
                    } else {
                        UIKitVariantPickerHost(
                            id: id,
                            value: selectedVariantId,
                            client: client,
                            onSelect: { sel in
                                selectedVariantId = sel.variantId
                                statusText = "Variant (UIKit): \(sel.variantId ?? "still") · repeat=\(repeatMode.rawValue)"
                                persistSelection(id: sel.stickerId, variantId: sel.variantId)
                            }
                        )
                        .frame(height: 72)
                    }
                }

                Text(statusText)
                    .font(.system(size: 12, weight: .medium))
                    .foregroundColor(Color(red: 0.22, green: 0.25, blue: 0.32))
                    .lineLimit(1)
                    .accessibilityIdentifier("status_label")

                if let credit = attributionText {
                    Text(credit)
                        .font(.system(size: 11))
                        .foregroundColor(Color(red: 0.42, green: 0.45, blue: 0.50))
                        .lineLimit(1)
                        .accessibilityIdentifier("credit_label")
                }
            }
            .padding(12)
            .background(Color.white)
            .overlay(
                RoundedRectangle(cornerRadius: 16)
                    .stroke(Color(red: 0.90, green: 0.91, blue: 0.92), lineWidth: 1)
            )
            .cornerRadius(16)
            .padding(.horizontal, 16)
            .padding(.vertical, 8)

            // Picker
            KwayriPicker(
                onSelect: { asset in
                    selectedId = asset.id
                    selectedVariantId = nil
                    attributionText = asset.attribution.text
                    statusText = "Selected: \(asset.id) (still)"
                    persistSelection(id: asset.id, variantId: nil)
                },
                lang: pickerLangOverride,
                client: client
            )
            .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .background(Color(red: 0.98, green: 0.98, blue: 0.99).ignoresSafeArea())
    }

    private func persistSelection(id: String, variantId: String?) {
        UserDefaults.standard.set(id, forKey: lastStickerKey)
        if let variantId {
            UserDefaults.standard.set(variantId, forKey: lastVariantKey)
        } else {
            UserDefaults.standard.removeObject(forKey: lastVariantKey)
        }
    }

    private func modePill(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(title)
                .font(.system(size: 11, weight: selected ? .bold : .regular))
                .foregroundColor(selected ? .white : Color(red: 0.07, green: 0.09, blue: 0.15))
                .padding(.horizontal, 7)
                .frame(height: 30)
                .background(selected ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.95, green: 0.96, blue: 0.97))
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }
}

private struct UIKitStickerHost: UIViewRepresentable {
    let id: String
    let animate: KwayriAnimate
    let trigger: KwayriTrigger
    let repeatMode: KwayriRepeat
    let client: KwayriClient
    let onLoad: (Asset) -> Void
    let onError: (Error) -> Void

    func makeUIView(context: Context) -> KwayriStickerView {
        let view = KwayriStickerView(frame: .zero)
        view.onLoad = onLoad
        view.onError = onError
        view.setSticker(id: id, client: client, animate: animate, trigger: trigger, repeat: repeatMode)
        return view
    }

    func updateUIView(_ uiView: KwayriStickerView, context: Context) {
        uiView.onLoad = onLoad
        uiView.onError = onError
        if uiView.stickerId != id
            || uiView.client !== client
            || uiView.animate != animate
            || uiView.trigger != trigger
            || uiView.repeatMode != repeatMode {
            uiView.setSticker(id: id, client: client, animate: animate, trigger: trigger, repeat: repeatMode)
        }
    }
}

private struct UIKitVariantPickerHost: UIViewRepresentable {
    let id: String
    let value: String?
    let client: KwayriClient
    let onSelect: (VariantSelection) -> Void

    func makeUIView(context: Context) -> KwayriVariantPickerView {
        let view = KwayriVariantPickerView(frame: .zero)
        view.onSelect = onSelect
        view.setSticker(id: id, client: client, value: .some(value))
        return view
    }

    func updateUIView(_ uiView: KwayriVariantPickerView, context: Context) {
        uiView.onSelect = onSelect
        uiView.setSticker(id: id, client: client, value: .some(value))
    }
}
