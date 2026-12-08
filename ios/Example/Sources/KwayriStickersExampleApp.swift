import SwiftUI
import KwayriStickers

@main
struct KwayriStickersExampleApp: App {
    private let client: KwayriClient

    init() {
        let infoOrigin = Bundle.main.object(forInfoDictionaryKey: "KwayriOrigin") as? String
        let trimmed = infoOrigin?.trimmingCharacters(in: .whitespacesAndNewlines)
        let origin = (trimmed != nil && !(trimmed!.isEmpty) && !trimmed!.hasPrefix("$("))
            ? trimmed!
            : KwayriConfig.defaultOrigin

        let client = KwayriClient(config: KwayriConfig(origin: origin))
        self.client = client
    }

    var body: some Scene {
        WindowGroup {
            ContentView(client: client)
                .kwayriClient(client)
        }
    }
}
