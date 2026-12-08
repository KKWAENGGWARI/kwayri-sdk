// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "KwayriStickers",
    defaultLocalization: "en",
    platforms: [
        .iOS(.v15),
        .macOS(.v12)
    ],
    products: [
        .library(
            name: "KwayriStickers",
            targets: ["KwayriStickers"]
        )
    ],
    targets: [
        .target(
            name: "KwayriStickers",
            path: "ios/Sources/KwayriStickers",
            resources: [
                .process("Resources")
            ]
        ),
        .testTarget(
            name: "KwayriStickersTests",
            dependencies: ["KwayriStickers"],
            path: "ios/Tests/KwayriStickersTests"
        )
    ]
)
