// swift-tools-version: 6.0
import PackageDescription

let package = Package(
    name: "NovaAgent",
    platforms: [
        .macOS(.v15),
    ],
    products: [
        .library(name: "NovaCore", targets: ["NovaCore"]),
        .executable(name: "NovaAgentMac", targets: ["NovaAgentMac"]),
    ],
    targets: [
        .target(
            name: "NovaCoreFFI",
            path: "Sources/NovaCoreFFI",
            publicHeadersPath: "include"
        ),
        .target(
            name: "NovaCore",
            dependencies: ["NovaCoreFFI"],
            path: "Sources/NovaCore",
            linkerSettings: [
                .unsafeFlags(["-L", "build/lib", "-lnova_ffi"]),
                .linkedLibrary("c++"),
                .linkedFramework("Metal"),
                .linkedFramework("MetalKit"),
                .linkedFramework("Foundation"),
                .linkedFramework("Accelerate"),
                .linkedFramework("Security"),
                .linkedFramework("SystemConfiguration"),
            ]
        ),
        .executableTarget(
            name: "NovaAgentMac",
            dependencies: ["NovaCore"],
            path: "Sources/NovaAgentMac"
        ),
        .testTarget(
            name: "NovaAgentMacTests",
            dependencies: ["NovaAgentMac", "NovaCore"],
            path: "Tests/NovaAgentMacTests"
        ),
    ]
)
