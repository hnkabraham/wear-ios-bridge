// swift-tools-version: 6.0
// SwiftPM manifest used by xtool (https://xtool.sh) to build the iOS app
// without Xcode. The Xcode project remains the primary build on macOS.

import PackageDescription

let package = Package(
    name: "WearOSoniOS",
    platforms: [
        .iOS(.v17),
        .macOS(.v14),
    ],
    products: [
        // xtool expects exactly one library product: the app.
        .library(name: "WearOSoniOS", targets: ["WearOSoniOS"]),
    ],
    dependencies: [
        .package(url: "https://github.com/apple/swift-protobuf.git", from: "1.27.0"),
    ],
    targets: [
        .target(
            name: "WearOSoniOS",
            dependencies: [
                .product(name: "SwiftProtobuf", package: "swift-protobuf"),
                "FoundationEssentials",
            ],
            path: "WearOSoniOS",
            exclude: [
                "Info.plist",
                "WearOSoniOS.entitlements",
                "Assets.xcassets",
                "PrivacyInfo.xcprivacy",
            ],
            swiftSettings: [
                .swiftLanguageMode(.v5),
                // The Linux toolchain's #Predicate macro plugin emits references to
                // FoundationEssentials; make the shim visible in every file.
                .unsafeFlags(["-Xfrontend", "-import-module", "-Xfrontend", "FoundationEssentials"]),
            ]
        ),
        .target(
            name: "FoundationEssentials",
            path: "xtool-support/FoundationEssentials"
        ),
    ]
)
