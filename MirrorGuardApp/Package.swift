// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "MirrorGuard",
    platforms: [.macOS(.v14)],
    products: [
        .executable(name: "MirrorGuard", targets: ["MirrorGuard"]),
    ],
    targets: [
        .executableTarget(
            name: "MirrorGuard",
            path: "Sources/MirrorGuard",
            swiftSettings: [
                .enableUpcomingFeature("ExistentialAny"),
            ]
        ),
    ]
)
