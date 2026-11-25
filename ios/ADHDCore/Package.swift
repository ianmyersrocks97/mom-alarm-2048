// swift-tools-version:5.9
import PackageDescription

// Pure state machine: no AlarmKit, no UIKit. `swift test` runs on any Mac (no simulator, no signing).
let package = Package(
  name: "ADHDCore",
  platforms: [.iOS("26.0"), .macOS(.v14)],
  products: [.library(name: "ADHDCore", targets: ["ADHDCore"])],
  targets: [
    .target(name: "ADHDCore"),
    .testTarget(name: "ADHDCoreTests", dependencies: ["ADHDCore"]),
  ]
)
