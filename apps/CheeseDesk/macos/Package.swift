// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "CheeseDeskMac",
    defaultLocalization: "zh-Hans",
    platforms: [
        .macOS(.v14)
    ],
    products: [
        .library(name: "CheeseCoreClient", targets: ["CheeseCoreClient"]),
        .library(name: "CheeseUI", targets: ["CheeseUI"]),
        .executable(name: "CheeseDeskApp", targets: ["CheeseDeskApp"])
    ],
    targets: [
        .target(
            name: "CheeseCoreClient",
            path: "Sources/CheeseCoreClient"
        ),
        .target(
            name: "CheeseUI",
            dependencies: ["CheeseCoreClient"],
            path: "Sources/CheeseUI"
        ),
        .executableTarget(
            name: "CheeseDeskApp",
            dependencies: ["CheeseCoreClient", "CheeseUI"],
            path: "Sources/CheeseDeskApp"
        )
    ]
)
