#if canImport(UIKit)
import UIKit

/// UIKit horizontal motion picker for one sticker (ASSET.md §6.3).
///
/// - First cell: still sticker image (`variantId == nil`, accessibilityLabel = `still`)
/// - Following cells: published variants in best order playing live (`files.motion`),
///   accessibilityLabel = `animationBy` (`@handle` or `creatorId`)
/// - If 0 variants exist, displays only the still cell.
/// - Selected cell shows an accent border + top-right checkmark badge.
public final class KwayriVariantPickerView: UIView {
    private struct CellItem {
        let variantId: String?
        let url: String
        let label: String
        let animated: Bool
    }

    private let scrollView = UIScrollView()
    private let stackView = UIStackView()
    private var loadTask: Task<Void, Never>?
    private var loadGeneration: Int = 0
    private var suppressObservers = false
    private var cellMediaTasks: [Task<Void, Never>] = []
    private var unsubscribe: (@Sendable () -> Void)?
    private var items: [CellItem] = []
    private var cellButtons: [(variantId: String?, button: UIButton, badge: UILabel)] = []

    public var onSelect: ((VariantSelection) -> Void)?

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
                reload()
            }
        }
    }

    /// Currently selected `variantId` (`nil` = still picture).
    public var value: String? {
        didSet {
            if !suppressObservers && value != oldValue {
                updateSelectionChrome()
            }
        }
    }

    /// Optional `creatorId` filter.
    public var by: String? {
        didSet {
            if !suppressObservers && by != oldValue {
                reload()
            }
        }
    }

    /// Optional UI language override for accessibility labels.
    public var lang: String? {
        didSet {
            if !suppressObservers && lang != oldValue {
                reload()
            }
        }
    }

    public var cellSize: CGFloat = 64 {
        didSet {
            let clamped = max(36, cellSize)
            if clamped != cellSize {
                cellSize = clamped
                return
            }
            if !suppressObservers && cellSize != oldValue {
                renderRow()
            }
        }
    }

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
        value: String? = nil,
        by: String? = nil,
        lang: String? = nil,
        cellSize: CGFloat = 64,
        client: KwayriClient? = nil,
        onSelect: ((VariantSelection) -> Void)? = nil
    ) {
        self.init(frame: .zero)
        suppressObservers = true
        self.cellSize = max(36, cellSize)
        self.onSelect = onSelect
        suppressObservers = false
        setSticker(id: id, client: client, value: .some(value), by: .some(by), lang: .some(lang))
    }

    private func commonInit() {
        backgroundColor = .clear
        scrollView.showsHorizontalScrollIndicator = false
        scrollView.showsVerticalScrollIndicator = false
        scrollView.translatesAutoresizingMaskIntoConstraints = false
        addSubview(scrollView)

        stackView.axis = .horizontal
        stackView.alignment = .center
        stackView.spacing = 8
        stackView.isLayoutMarginsRelativeArrangement = true
        stackView.layoutMargins = UIEdgeInsets(top: 4, left: 4, bottom: 4, right: 4)
        stackView.translatesAutoresizingMaskIntoConstraints = false
        scrollView.addSubview(stackView)

        NSLayoutConstraint.activate([
            scrollView.leadingAnchor.constraint(equalTo: leadingAnchor),
            scrollView.trailingAnchor.constraint(equalTo: trailingAnchor),
            scrollView.topAnchor.constraint(equalTo: topAnchor),
            scrollView.bottomAnchor.constraint(equalTo: bottomAnchor),

            stackView.leadingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.leadingAnchor),
            stackView.trailingAnchor.constraint(equalTo: scrollView.contentLayoutGuide.trailingAnchor),
            stackView.topAnchor.constraint(equalTo: scrollView.contentLayoutGuide.topAnchor),
            stackView.bottomAnchor.constraint(equalTo: scrollView.contentLayoutGuide.bottomAnchor),
            stackView.heightAnchor.constraint(equalTo: scrollView.frameLayoutGuide.heightAnchor)
        ])
    }

    public override var intrinsicContentSize: CGSize {
        CGSize(width: UIView.noIntrinsicMetric, height: cellSize + 8)
    }

    public func setSticker(
        id: String?,
        client: KwayriClient? = nil,
        value: String?? = nil,
        by: String?? = nil,
        lang: String?? = nil
    ) {
        let prevId = self.stickerId
        let prevClient = self.client
        let prevBy = self.by
        let prevLang = self.lang
        suppressObservers = true
        if let client { self.client = client }
        if let value { self.value = value }
        if let by { self.by = by }
        if let lang { self.lang = lang }
        self.stickerId = id
        suppressObservers = false
        let clientChanged = prevClient !== self.client
        let needsReload = prevId != self.stickerId || clientChanged || prevBy != self.by || prevLang != self.lang
        if clientChanged {
            resubscribe()
        }
        if needsReload {
            reload()
        } else {
            updateSelectionChrome()
        }
    }

    public override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil {
            resubscribe()
            if items.isEmpty, let id = stickerId, !id.isEmpty {
                reload()
            }
        } else {
            unsubscribe?()
            unsubscribe = nil
        }
    }

    private func activeClient() -> KwayriClient {
        client ?? Kwayri.defaultClient
    }

    private func resubscribe() {
        unsubscribe?()
        unsubscribe = nil
        guard window != nil else { return }
        unsubscribe = activeClient().subscribe { [weak self] change in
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
            items = []
            renderRow()
            return
        }
        let c = activeClient()
        let strings = PickerStrings(lang: lang ?? c.lang)
        let sizeLogical = Double(cellSize)
        let scale = Double(window?.screen.scale ?? UIScreen.main.scale)
        let byFilter = by

        loadTask = Task { [weak self] in
            guard let self else { return }
            guard let asset = try? await c.draw(id) else {
                if !Task.isCancelled {
                    await MainActor.run {
                        guard !Task.isCancelled, self.loadGeneration == gen else { return }
                        self.items = []
                        self.renderRow()
                    }
                }
                return
            }
            if Task.isCancelled { return }
            let variants = await c.variants(asset.id, by: byFilter)
            if Task.isCancelled { return }

            var built: [CellItem] = []
            if let still = ToAsset.pickFile(asset: asset, size: sizeLogical, scale: scale, animate: false) {
                built.append(CellItem(variantId: nil, url: still.url, label: strings.still, animated: false))
            }
            for v in variants {
                guard let motionURL = v.files.motion?.url else { continue }
                built.append(CellItem(variantId: v.id, url: motionURL, label: strings.variantLabel(v), animated: true))
            }

            await MainActor.run {
                guard !Task.isCancelled, self.loadGeneration == gen else { return }
                self.items = built
                self.renderRow()
            }
        }
    }

    private func renderRow() {
        for task in cellMediaTasks { task.cancel() }
        cellMediaTasks.removeAll()
        for view in stackView.arrangedSubviews {
            stackView.removeArrangedSubview(view)
            view.removeFromSuperview()
        }
        cellButtons.removeAll()
        invalidateIntrinsicContentSize()

        guard let id = stickerId else { return }
        let gen = loadGeneration
        let c = activeClient()
        let accent = UIColor(red: 0.239, green: 0.302, blue: 0.961, alpha: 1.0)
        let cellBg = UIColor(red: 0.957, green: 0.961, blue: 0.973, alpha: 1.0)

        for (index, item) in items.enumerated() {
            let isSelected = value == item.variantId
            let button = UIButton(type: .custom)
            button.tag = index
            button.backgroundColor = cellBg
            button.layer.cornerRadius = 14
            button.layer.borderWidth = 2
            button.layer.borderColor = (isSelected ? accent : UIColor.clear).cgColor
            button.clipsToBounds = true
            button.accessibilityLabel = item.label
            button.accessibilityIdentifier = "kwayri-variant-\(item.variantId ?? "still")"
            button.accessibilityTraits = isSelected ? [.button, .selected] : .button
            button.translatesAutoresizingMaskIntoConstraints = false
            NSLayoutConstraint.activate([
                button.widthAnchor.constraint(equalToConstant: cellSize),
                button.heightAnchor.constraint(equalToConstant: cellSize)
            ])

            let canvas = AnimatedImageCanvasView()
            canvas.translatesAutoresizingMaskIntoConstraints = false
            button.addSubview(canvas)
            NSLayoutConstraint.activate([
                canvas.leadingAnchor.constraint(equalTo: button.leadingAnchor, constant: 4),
                canvas.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -4),
                canvas.topAnchor.constraint(equalTo: button.topAnchor, constant: 4),
                canvas.bottomAnchor.constraint(equalTo: button.bottomAnchor, constant: -4)
            ])

            let badge = UILabel()
            badge.text = "✓"
            badge.textColor = .white
            badge.font = .systemFont(ofSize: 10, weight: .bold)
            badge.textAlignment = .center
            badge.backgroundColor = accent
            badge.layer.cornerRadius = 8
            badge.clipsToBounds = true
            badge.isHidden = !isSelected
            badge.isAccessibilityElement = false
            badge.translatesAutoresizingMaskIntoConstraints = false
            button.addSubview(badge)
            NSLayoutConstraint.activate([
                badge.widthAnchor.constraint(equalToConstant: 16),
                badge.heightAnchor.constraint(equalToConstant: 16),
                badge.topAnchor.constraint(equalTo: button.topAnchor, constant: 3),
                badge.trailingAnchor.constraint(equalTo: button.trailingAnchor, constant: -3)
            ])

            button.addAction(UIAction { [weak self] _ in
                guard let self else { return }
                self.value = item.variantId
                c.signal(
                    item.variantId != nil ? TelemetrySignalType.variantPick : TelemetrySignalType.pick,
                    data: TelemetrySignalData(
                        stickerId: id,
                        variantId: item.variantId,
                        packId: ToAsset.packOfSticker(id),
                        lang: c.lang
                    )
                )
                self.onSelect?(VariantSelection(stickerId: id, variantId: item.variantId))
            }, for: .touchUpInside)

            // Load & decode cell media off the main thread, guarding against stale generations
            let targetURL = item.url
            let allowAnim = item.animated
            let mediaTask = Task.detached(priority: .userInitiated) { [weak self, weak canvas] in
                guard let data = try? await c.loadMediaData(url: targetURL) else { return }
                guard !Task.isCancelled else { return }
                guard let decoded = DecodedStickerImage.decode(data: data, allowAnimation: allowAnim) else { return }
                guard !Task.isCancelled else { return }
                await MainActor.run {
                    guard !Task.isCancelled, let self, self.loadGeneration == gen, let canvas else { return }
                    canvas.setImage(decoded, animate: allowAnim, mode: .loop, restingImage: decoded.firstFrame)
                }
            }
            cellMediaTasks.append(mediaTask)

            stackView.addArrangedSubview(button)
            cellButtons.append((item.variantId, button, badge))
        }
    }

    private func updateSelectionChrome() {
        let accent = UIColor(red: 0.239, green: 0.302, blue: 0.961, alpha: 1.0)
        for entry in cellButtons {
            let isSelected = value == entry.variantId
            entry.button.layer.borderColor = (isSelected ? accent : UIColor.clear).cgColor
            entry.button.accessibilityTraits = isSelected ? [.button, .selected] : .button
            entry.badge.isHidden = !isSelected
        }
    }

    deinit {
        loadTask?.cancel()
        for task in cellMediaTasks { task.cancel() }
        unsubscribe?()
    }
}
#endif
