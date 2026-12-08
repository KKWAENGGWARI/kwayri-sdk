import Foundation

struct PickerStrings {
    private let bundles: [Bundle]

    init(lang: String) {
        let chain = LocaleChain.buildChain(lang)
        var resolved: [Bundle] = []
        for code in chain {
            if let path = Bundle.module.path(forResource: code, ofType: "lproj"),
               let b = Bundle(path: path) {
                resolved.append(b)
            }
        }
        if let enPath = Bundle.module.path(forResource: "en", ofType: "lproj"),
           let enBundle = Bundle(path: enPath),
           !resolved.contains(where: { $0.bundlePath == enBundle.bundlePath }) {
            resolved.append(enBundle)
        }
        resolved.append(Bundle.module)
        self.bundles = resolved
    }

    var searchPlaceholder: String { lookup("searchPlaceholder") }
    var searchLabel: String { lookup("searchLabel") }
    var clear: String { lookup("clear") }
    var recent: String { lookup("recent") }
    var all: String { lookup("all") }
    var noResultsHint: String { lookup("noResultsHint") }
    var loadError: String { lookup("loadError") }
    var offline: String { lookup("offline") }
    var retry: String { lookup("retry") }
    var loading: String { lookup("loading") }
    var still: String { lookup("still") }
    var animationByAnonymous: String { lookup("animationByAnonymous") }

    func noResults(_ query: String) -> String { format("noResults", query) }
    func stickerLabel(_ title: String) -> String { format("stickerLabel", title) }
    func packLabel(_ name: String) -> String { format("packLabel", name) }
    func animationBy(_ name: String) -> String { format("animationBy", name) }

    /// Accessible label for a variant cell: official → Kwayri, handle → `@handle`, anonymous → localized key (never `creatorId`).
    func variantLabel(_ variant: Variant) -> String {
        if let who = KwayriVariants.creatorDisplayName(variant) {
            return animationBy(who)
        }
        return animationByAnonymous
    }

    func lookup(_ key: String) -> String {
        let sentinel = "__KWAYRI_MISSING__"
        for b in bundles {
            let value = b.localizedString(forKey: key, value: sentinel, table: "Localizable")
            if value != sentinel {
                return value
            }
        }
        return key
    }

    private func format(_ key: String, _ arg: String) -> String {
        let template = lookup(key)
        if template.contains("%@") {
            return String(format: template, arg)
        }
        return template
    }
}
