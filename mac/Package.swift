// swift-tools-version:6.0
import PackageDescription

let package = Package(
    name: "Twining",
    platforms: [.macOS(.v14)],
    targets: [
        .target(name: "TwiningCore"),
        .executableTarget(name: "Twining", dependencies: ["TwiningCore"]),
        .executableTarget(name: "TwiningPeer", dependencies: ["TwiningCore"]),
        .testTarget(name: "TwiningCoreTests", dependencies: ["TwiningCore"]),
        .testTarget(name: "TwiningLiveTests", dependencies: ["Twining"]),
    ],
    swiftLanguageModes: [.v5]
)
