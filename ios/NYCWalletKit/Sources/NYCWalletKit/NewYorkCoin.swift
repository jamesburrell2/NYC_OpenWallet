import Foundation

/// The network's constants, from chainparams.cpp in NewYorkCoin Core and the Android wallet.
public enum NewYorkCoin {
    public static let ticker = "NYC"
    public static let bip44CoinType: UInt32 = 179
    static let p2pkhVersion: UInt8 = 60
    /// v1.x nodes and the Android wallet write pay-to-script addresses with 22. Core v2 also reads 52.
    static let p2shVersions: [UInt8] = [22, 52]
    static let bech32Prefix = "nyc"
    public static let uriScheme = "newyorkcoin"

    /// Mining rewards can be spent after 30 blocks; the wallet waits 100, as on Android.
    static let coinbaseDepth = 100

    /// Whether the network enforces SegWit. It doesn't yet: NewYorkCoin Core v2.1.2 turns SegWit on
    /// when 95% of miners signal for it, at a height nobody knows in advance. Until then anyone can
    /// spend coins sent to a nyc1 address, so the wallet never shows one and refuses to pay one.
    /// Change this only once the node reports `csv_segwit` as active.
    public static let segwitIsEnforced = false
}

public enum AddressError: Error, Equatable {
    case notAnAddress
    case otherCoin
    /// A nyc1 address, which isn't safe to pay until the network enforces SegWit.
    case segwitNotActive
}

/// An address the wallet can pay.
public struct Address: Hashable, Sendable {
    public enum Kind: Hashable, Sendable { case publicKeyHash, scriptHash }

    public let kind: Kind
    public let hash: Data

    init(publicKey: Data) {
        kind = .publicKeyHash
        hash = Hash.hash160(publicKey)
    }

    public init(_ string: String) throws {
        let text = string.trimmingCharacters(in: .whitespacesAndNewlines)
        if text.lowercased().hasPrefix(NewYorkCoin.bech32Prefix + "1") { throw AddressError.segwitNotActive }
        guard let payload = Base58.decodeCheck(text), payload.count == 21 else { throw AddressError.notAnAddress }
        switch payload[0] {
        case NewYorkCoin.p2pkhVersion: kind = .publicKeyHash
        case let version where NewYorkCoin.p2shVersions.contains(version): kind = .scriptHash
        default: throw AddressError.otherCoin
        }
        hash = Data(payload.dropFirst())
    }

    /// Reads the address back out of an output script, for the two kinds the wallet knows.
    init?(script: Data) {
        let s = Data(script)
        if s.count == 25, s.prefix(3) == Data([0x76, 0xa9, 0x14]), s.suffix(2) == Data([0x88, 0xac]) {
            kind = .publicKeyHash
            hash = Data(s[3..<23])
        } else if s.count == 23, s.prefix(2) == Data([0xa9, 0x14]), s[22] == 0x87 {
            kind = .scriptHash
            hash = Data(s[2..<22])
        } else {
            return nil
        }
    }

    public var string: String {
        let version = kind == .publicKeyHash ? NewYorkCoin.p2pkhVersion : NewYorkCoin.p2shVersions[0]
        return Base58.encodeCheck(Data([version]) + hash)
    }

    var script: Data {
        switch kind {
        case .publicKeyHash: return Data([0x76, 0xa9, 0x14]) + hash + Data([0x88, 0xac])
        case .scriptHash: return Data([0xa9, 0x14]) + hash + Data([0x87])
        }
    }

    /// The name an Electrum server knows this address by.
    var scriptHash: String { Data(Hash.sha256(script).reversed()).hex }
}
