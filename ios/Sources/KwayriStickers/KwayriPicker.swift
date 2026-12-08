#if canImport(SwiftUI) && canImport(UIKit)
import SwiftUI
import UIKit

/// SwiftUI sticker picker with search, localized emotion chips, device-local recent tab,
/// pack tabs, offline/empty/retry states, and fixed "AI sticker by Kwayri" credit footer.
public struct KwayriPicker: View {
    private static let tabRecent = "__recent__"

    private let onSelect: (Asset) -> Void
    private let langOverride: String?
    private let emotionsFilter: [String]?
    private let explicitClient: KwayriClient?

    @Environment(\.kwayriClient) private var envClient
    @Environment(\.openURL) private var openURL

    @State private var collections: [CollectionSummary] = []
    @State private var allEmotions: [EmotionChip] = []
    @State private var recentAssets: [Asset] = []
    @State private var gridStickers: [Asset] = []

    @State private var query: String = ""
    @State private var debouncedQuery: String = ""
    @State private var selectedEmotion: String?
    @State private var selectedTab: String?
    @State private var isLoading: Bool = true
    @State private var loadError: String?
    @State private var offlineWithRecent: Bool = false
    @State private var baseUpdateRevision: Int = 0
    @State private var updateRevision: Int = 0
    @State private var recentRevision: Int = 0
    @State private var reloadTrigger: Int = 0
    @State private var gridReloadTrigger: Int = 0
    @State private var unsubscribeBase: (@Sendable () -> Void)?
    @State private var unsubscribe: (@Sendable () -> Void)?
    @State private var subscribedBaseId: ObjectIdentifier?
    @State private var subscribedClientId: ObjectIdentifier?

    public init(
        onSelect: @escaping (Asset) -> Void,
        lang: String? = nil,
        emotions: [String]? = nil,
        client: KwayriClient? = nil
    ) {
        self.onSelect = onSelect
        self.langOverride = lang
        self.emotionsFilter = emotions
        self.explicitClient = client
    }

    private var baseClient: KwayriClient {
        explicitClient ?? envClient ?? Kwayri.defaultClient
    }

    private var activeClient: KwayriClient {
        baseClient.forLang(langOverride)
    }

    private var strings: PickerStrings {
        PickerStrings(lang: langOverride ?? activeClient.lang)
    }

    private var visibleEmotions: [EmotionChip] {
        guard let filter = emotionsFilter else { return allEmotions }
        let allow = Set(filter)
        return allEmotions.filter { allow.contains($0.id) }
    }

    private let columns = Array(repeating: GridItem(.flexible(), spacing: 8), count: 4)

    public var body: some View {
        let _ = (baseUpdateRevision, updateRevision)
        let currentClient = activeClient
        let currentBaseId = ObjectIdentifier(baseClient)
        let currentClientId = ObjectIdentifier(currentClient)
        let s = strings
        VStack(spacing: 0) {
            // 1. Search bar
            HStack(spacing: 6) {
                TextField(s.searchPlaceholder, text: $query)
                    .font(.system(size: 15))
                    .foregroundColor(Color(red: 0.07, green: 0.09, blue: 0.15))
                    .textInputAutocapitalization(.never)
                    .disableAutocorrection(true)
                    .accessibilityLabel(s.searchLabel)
                    .frame(minHeight: 44)

                if !query.isEmpty {
                    Button {
                        query = ""
                    } label: {
                        Text("×")
                            .font(.system(size: 20, weight: .medium))
                            .foregroundColor(Color(red: 0.22, green: 0.25, blue: 0.32))
                            .frame(width: 44, height: 44)
                    }
                    .accessibilityLabel(s.clear)
                }
            }
            .padding(.leading, 12)
            .padding(.trailing, 4)
            .background(Color(red: 0.95, green: 0.96, blue: 0.97))
            .overlay(
                RoundedRectangle(cornerRadius: 12)
                    .stroke(Color(red: 0.82, green: 0.84, blue: 0.86), lineWidth: 1)
            )
            .cornerRadius(12)
            .padding(.horizontal, 12)
            .padding(.top, 8)
            .padding(.bottom, 6)

            // 2. Emotion chips
            if !visibleEmotions.isEmpty {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        chipButton(label: s.all, selected: selectedEmotion == nil) {
                            selectedEmotion = nil
                        }
                        ForEach(visibleEmotions) { chip in
                            chipButton(label: chip.label, selected: selectedEmotion == chip.id) {
                                selectedEmotion = (selectedEmotion == chip.id) ? nil : chip.id
                            }
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 4)
                }
            }

            // 3. Offline notice (when showing cached recent stickers)
            if offlineWithRecent {
                Text(s.offline)
                    .font(.system(size: 13))
                    .foregroundColor(Color(red: 0.12, green: 0.16, blue: 0.22))
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .padding(.horizontal, 14)
                    .padding(.vertical, 8)
                    .background(Color(red: 0.95, green: 0.96, blue: 0.97))
            }

            // 4. Recent + Pack tabs (hidden when searching or filtering by emotion)
            if debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                && selectedEmotion == nil
                && (!recentAssets.isEmpty || !collections.isEmpty) {
                ScrollView(.horizontal, showsIndicators: false) {
                    // Lazy: only the covers scrolled into view are requested (60+ packs would load every cover).
                    LazyHStack(spacing: 8) {
                        if !recentAssets.isEmpty {
                            let isSel = selectedTab == Self.tabRecent
                            Button {
                                selectedTab = Self.tabRecent
                            } label: {
                                Text(s.recent)
                                    .font(.system(size: 13, weight: isSel ? .bold : .regular))
                                    .foregroundColor(isSel ? .white : Color(red: 0.07, green: 0.09, blue: 0.15))
                                    .padding(.horizontal, 12)
                                    .frame(minWidth: 48, minHeight: 44)
                                    .background(isSel ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.95, green: 0.96, blue: 0.97))
                                    .overlay(
                                        RoundedRectangle(cornerRadius: 10)
                                            .stroke(isSel ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.90, green: 0.91, blue: 0.92), lineWidth: isSel ? 2 : 1)
                                    )
                                    .cornerRadius(10)
                            }
                        }
                        ForEach(collections) { col in
                            let isSel = selectedTab == col.id
                            Button {
                                selectedTab = col.id
                            } label: {
                                ZStack {
                                    if let cover = col.cover {
                                        PickerThumbView(url: cover, client: activeClient)
                                    }
                                }
                                .frame(width: 44, height: 44)
                                .padding(4)
                                .background(isSel ? Color(red: 0.90, green: 0.91, blue: 0.92) : Color(red: 0.98, green: 0.98, blue: 0.99))
                                .overlay(
                                    RoundedRectangle(cornerRadius: 10)
                                        .stroke(isSel ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.90, green: 0.91, blue: 0.92), lineWidth: isSel ? 2 : 1)
                                )
                                .cornerRadius(10)
                            }
                            .accessibilityLabel(s.packLabel(col.name))
                        }
                    }
                    .padding(.horizontal, 12)
                    .padding(.vertical, 6)
                }
            }

            // 5. Main grid or state view
            ZStack {
                if let err = loadError {
                    VStack(spacing: 12) {
                        Text(err)
                            .font(.system(size: 14))
                            .foregroundColor(Color(red: 0.07, green: 0.09, blue: 0.15))
                            .multilineTextAlignment(.center)
                        Button {
                            reloadTrigger += 1
                        } label: {
                            Text(s.retry)
                                .font(.system(size: 14, weight: .bold))
                                .foregroundColor(.white)
                                .padding(.horizontal, 20)
                                .frame(minHeight: 44)
                                .background(Color(red: 0.07, green: 0.09, blue: 0.15))
                                .cornerRadius(10)
                        }
                    }
                    .padding(24)
                } else if isLoading && gridStickers.isEmpty {
                    ProgressView()
                        .accessibilityLabel(s.loading)
                } else if !isLoading && gridStickers.isEmpty
                            && (!debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty || selectedEmotion != nil) {
                    let qLabel = debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
                        ? (allEmotions.first(where: { $0.id == selectedEmotion })?.label ?? "")
                        : debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines)
                    VStack(spacing: 6) {
                        Text(s.noResults(qLabel))
                            .font(.system(size: 15, weight: .bold))
                            .foregroundColor(Color(red: 0.07, green: 0.09, blue: 0.15))
                            .multilineTextAlignment(.center)
                        Text(s.noResultsHint)
                            .font(.system(size: 13))
                            .foregroundColor(Color(red: 0.29, green: 0.33, blue: 0.39))
                            .multilineTextAlignment(.center)
                    }
                    .padding(24)
                } else {
                    ScrollView {
                        LazyVGrid(columns: columns, spacing: 8) {
                            ForEach(gridStickers) { asset in
                                let file = ToAsset.pickFile(asset: asset, size: 80, scale: 2, animate: false)
                                Button {
                                    handleSelect(asset)
                                } label: {
                                    ZStack {
                                        if let url = file?.url {
                                            PickerThumbView(url: url, client: activeClient)
                                        }
                                    }
                                    .aspectRatio(1, contentMode: .fit)
                                    .padding(4)
                                }
                                .buttonStyle(.plain)
                                .accessibilityLabel(s.stickerLabel(asset.title))
                            }
                        }
                        .padding(12)
                    }
                }
            }
            .frame(maxWidth: .infinity, maxHeight: .infinity)

            // 6. Fixed attribution footer (never translated)
            Divider()
            Button {
                if let url = URL(string: Attribution.defaultURL) {
                    openURL(url)
                }
            } label: {
                Text(Attribution.defaultText)
                    .font(.system(size: 12))
                    .foregroundColor(Color(red: 0.29, green: 0.33, blue: 0.39))
                    .frame(maxWidth: .infinity, minHeight: 40)
            }
            .buttonStyle(.plain)
        }
        .background(Color.white)
        .onAppear {
            attachSubscriptions()
        }
        .onChange(of: currentBaseId) { _ in
            attachSubscriptions()
        }
        .onChange(of: currentClientId) { _ in
            attachSubscriptions()
        }
        .onDisappear {
            detachSubscriptions()
        }
        .task(id: query) {
            if query.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                debouncedQuery = ""
            } else {
                try? await Task.sleep(nanoseconds: 140_000_000)
                if !Task.isCancelled {
                    debouncedQuery = query
                }
            }
        }
        .task(id: "\(currentClientId)|\(reloadTrigger)") {
            attachSubscriptionsIfNeeded()
            if reloadTrigger > 0 {
                // "Retry" is the person asking: check now instead of waiting for the next automatic attempt.
                _ = await currentClient.refresh()
            }
            await loadInitial(client: currentClient)
            if loadError == nil {
                gridReloadTrigger += 1
            }
        }
        .task(id: "\(currentClientId)|\(updateRevision)") {
            if updateRevision > 0 {
                await refreshOnUpdate(client: currentClient)
            }
        }
        .task(id: "\(currentClientId)|\(recentRevision)") {
            if recentRevision > 0 {
                await loadRecentOnly(client: currentClient)
            }
        }
        .task(id: "\(currentClientId)|\(debouncedQuery)|\(selectedEmotion ?? "")|\(selectedTab ?? "")|\(updateRevision)|\(gridReloadTrigger)") {
            await loadGrid(client: currentClient)
        }
    }

    private func attachSubscriptionsIfNeeded() {
        let baseId = ObjectIdentifier(baseClient)
        let activeId = ObjectIdentifier(activeClient)
        if subscribedBaseId == baseId && subscribedClientId == activeId && unsubscribe != nil {
            return
        }
        attachSubscriptions()
    }

    private func attachSubscriptions() {
        detachSubscriptions()
        let base = baseClient
        let active = activeClient
        subscribedBaseId = ObjectIdentifier(base)
        subscribedClientId = ObjectIdentifier(active)
        if active === base {
            unsubscribe = active.subscribe { change in
                Task { @MainActor in
                    switch change {
                    case .update:
                        baseUpdateRevision += 1
                        updateRevision += 1
                    case .recent:
                        recentRevision += 1
                    }
                }
            }
        } else {
            unsubscribeBase = base.subscribe { change in
                guard change == .update else { return }
                Task { @MainActor in
                    baseUpdateRevision += 1
                }
            }
            unsubscribe = active.subscribe { change in
                Task { @MainActor in
                    switch change {
                    case .update:
                        updateRevision += 1
                    case .recent:
                        recentRevision += 1
                    }
                }
            }
        }
    }

    private func detachSubscriptions() {
        unsubscribeBase?()
        unsubscribeBase = nil
        unsubscribe?()
        unsubscribe = nil
        subscribedBaseId = nil
        subscribedClientId = nil
    }

    private func chipButton(label: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Text(label)
                .font(.system(size: 13, weight: selected ? .bold : .regular))
                .foregroundColor(selected ? .white : Color(red: 0.07, green: 0.09, blue: 0.15))
                .padding(.horizontal, 14)
                .frame(minHeight: 38)
                .background(selected ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.98, green: 0.98, blue: 0.99))
                .overlay(
                    Capsule()
                        .stroke(selected ? Color(red: 0.07, green: 0.09, blue: 0.15) : Color(red: 0.82, green: 0.84, blue: 0.86), lineWidth: 1)
                )
                .clipShape(Capsule())
        }
        .buttonStyle(.plain)
    }

    private func loadInitial(client c: KwayriClient) async {
        isLoading = true
        loadError = nil
        offlineWithRecent = false
        let rec = await c.recentStickers()
        if Task.isCancelled { return }
        recentAssets = rec
        do {
            let cols = try await c.collections()
            let emos = (try? await c.emotions()) ?? []
            if Task.isCancelled { return }
            collections = cols
            allEmotions = emos
            if selectedTab == nil
                || (selectedTab == Self.tabRecent && rec.isEmpty)
                || (selectedTab != Self.tabRecent && !cols.contains(where: { $0.id == selectedTab })) {
                selectedTab = rec.isEmpty ? cols.first?.id : Self.tabRecent
            }
            if let sel = selectedEmotion, !emos.contains(where: { $0.id == sel }) {
                selectedEmotion = nil
            }
            isLoading = false
        } catch {
            if Task.isCancelled { return }
            isLoading = false
            if !rec.isEmpty {
                offlineWithRecent = true
                selectedTab = Self.tabRecent
                gridStickers = rec
            } else {
                loadError = strings.loadError
            }
        }
    }

    /// Client changed (catalog update, new language file downloaded, or withdrawal): refresh recents,
    /// pack names, and emotion chips in place without flashing a loading spinner.
    private func refreshOnUpdate(client c: KwayriClient) async {
        let rec = await c.recentStickers()
        if Task.isCancelled { return }
        recentAssets = rec
        if let cols = try? await c.collections(), !Task.isCancelled {
            if !cols.isEmpty {
                collections = cols
                if loadError != nil { loadError = nil }
                offlineWithRecent = false
            }
        }
        if let emos = try? await c.emotions(), !Task.isCancelled {
            allEmotions = emos
            if let sel = selectedEmotion, !emos.contains(where: { $0.id == sel }) {
                selectedEmotion = nil
            }
        }
        applyRecent(rec)
        if selectedTab == nil {
            selectedTab = collections.first?.id
        }
    }

    private func loadRecentOnly(client c: KwayriClient) async {
        let rec = await c.recentStickers()
        if Task.isCancelled { return }
        recentAssets = rec
        applyRecent(rec)
    }

    /// The one place a new recent list reaches the screen (a pick, a catalog update, a withdrawal, a language change):
    /// while the Recent tab is showing, its grid takes the new list at once (withdrawn stickers leave, titles follow the
    /// language); an emptied list moves to the first pack. Mirrors Android `recentGridKey`.
    private func applyRecent(_ rec: [Asset]) {
        guard selectedTab == Self.tabRecent else { return }
        if rec.isEmpty {
            selectedTab = collections.first?.id
            return
        }
        let trimmed = debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed.isEmpty && selectedEmotion == nil {
            gridStickers = rec
        }
    }

    /// The grid only. Pack names, chips and recents follow a catalog or language change in `refreshOnUpdate` (once per update);
    /// typing, chips and tabs never re-read them.
    private func loadGrid(client c: KwayriClient) async {
        let trimmed = debouncedQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        if !trimmed.isEmpty || selectedEmotion != nil {
            isLoading = true
            loadError = nil
            do {
                let results = try await c.search(debouncedQuery, options: SearchOptions(emotion: selectedEmotion, limit: 60))
                if Task.isCancelled { return }
                gridStickers = results
            } catch {
                if Task.isCancelled { return }
                gridStickers = []
                loadError = strings.loadError
            }
            isLoading = false
            return
        }

        guard let tab = selectedTab else { return }
        if tab == Self.tabRecent {
            gridStickers = recentAssets
            loadError = nil
            isLoading = false
            return
        }

        isLoading = true
        loadError = nil
        do {
            let stickers = try await c.collection(tab)?.stickers ?? []
            if Task.isCancelled { return }
            gridStickers = stickers
        } catch {
            if Task.isCancelled { return }
            gridStickers = []
            loadError = strings.loadError
        }
        isLoading = false
    }

    private func handleSelect(_ asset: Asset) {
        let c = activeClient
        if c.isWithdrawn(asset.id) {
            gridStickers.removeAll { $0.id == asset.id }
            recentAssets.removeAll { $0.id == asset.id }
            return
        }
        Task {
            let full: Asset
            do {
                full = try await c.get(asset.id) ?? asset
            } catch KwayriError.withdrawn {
                await MainActor.run {
                    gridStickers.removeAll { $0.id == asset.id }
                    recentAssets.removeAll { $0.id == asset.id }
                }
                return
            } catch {
                if c.isWithdrawn(asset.id) {
                    await MainActor.run {
                        gridStickers.removeAll { $0.id == asset.id }
                        recentAssets.removeAll { $0.id == asset.id }
                    }
                    return
                }
                full = asset
            }
            c.recordRecent(full.id)
            c.signal(
                TelemetrySignalType.pick,
                data: TelemetrySignalData(
                    stickerId: full.id,
                    variantId: nil,
                    packId: full.collection.id,
                    lang: c.lang
                )
            )
            await MainActor.run {
                onSelect(full)
            }
        }
    }
}

private struct PickerThumbView: View {
    let url: String
    let client: KwayriClient
    @State private var uiImage: UIImage?
    @State private var loadedURL: String?

    var body: some View {
        Group {
            if let img = uiImage {
                Image(uiImage: img)
                    .resizable()
                    .scaledToFit()
            } else {
                Color.clear
            }
        }
        .task(id: url) {
            if loadedURL != url {
                uiImage = nil
            }
            let targetURL = url
            let c = client
            // Disk cache read, SHA-256 and UIImage decode all stay off the main thread (CACHE.md / R64).
            let img: UIImage? = await Task.detached(priority: .userInitiated) {
                guard let data = try? await c.loadMediaData(url: targetURL) else { return nil }
                guard !Task.isCancelled else { return nil }
                return UIImage(data: data)
            }.value
            if !Task.isCancelled {
                loadedURL = targetURL
                uiImage = img
            }
        }
    }
}
#endif
