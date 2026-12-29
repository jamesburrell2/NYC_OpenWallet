// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "NYCWalletKit",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [
        .library(name: "NYCWalletKit", targets: ["NYCWalletKit"]),
    ],
    targets: [
        .target(
            name: "CSecp256k1",
            exclude: ["COPYING", "VENDORED.md"],
            sources: ["src/secp256k1.c", "src/precomputed_ecmult.c", "src/precomputed_ecmult_gen.c"]
        ),
        .target(name: "NYCWalletKit", dependencies: ["CSecp256k1"]),
        .testTarget(name: "NYCWalletKitTests", dependencies: ["NYCWalletKit"]),
    ]
)
