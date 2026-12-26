// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "VeriSyncSwift",
    platforms: [
        .iOS(.v15),
        .macOS(.v13),
    ],
    products: [
        .library(
            name: "VeriSyncSwift",
            targets: ["VeriSyncSwift"]
        ),
    ],
    targets: [
        .target(
            name: "VeriSyncSwift",
            path: "swift/Sources/VeriSyncSwift",
            linkerSettings: [
                .linkedLibrary("sqlite3"),
            ]
        ),
        .executableTarget(
            name: "VeriSyncSwiftVerify",
            dependencies: ["VeriSyncSwift"],
            path: "swift/Sources/VeriSyncSwiftVerify"
        ),
    ]
)
