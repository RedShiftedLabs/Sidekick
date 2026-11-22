// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "Sidekick",
    platforms: [.macOS(.v14)],
    products: [
        .executable(name: "Sidekick", targets: ["Sidekick"]),
    ],
    targets: [
        .executableTarget(
            name: "Sidekick",
            path: "Sources/Sidekick",
            swiftSettings: [
                .enableUpcomingFeature("ExistentialAny"),
            ]
        ),
    ]
)
