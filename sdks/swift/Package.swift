// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CheeseIMSDK",
    platforms: [
        .iOS(.v18),
        .macOS(.v14),
    ],
    products: [
        .library(
            name: "CheeseIMSDK",
            targets: ["CheeseIMSDK"]
        ),
    ],
    targets: [
        .target(
            name: "CheeseIMSDK",
            path: "Sources/CheeseIMSDK"
        ),
        .testTarget(
            name: "CheeseIMSDKTests",
            dependencies: ["CheeseIMSDK"],
            path: "Tests/CheeseIMSDKTests"
        ),
    ]
)
