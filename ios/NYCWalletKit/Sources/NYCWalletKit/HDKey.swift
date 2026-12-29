import Foundation

public enum HDKeyError: Error { case invalidSeed, hardenedFromPublic, invalidEncoding }

/// A BIP32 private key.
struct HDPrivateKey {
    static let hardened: UInt32 = 0x8000_0000

    let key: Data
    let chainCode: Data

    init(seed: Data) throws {
        let i = Hash.hmacSHA512(key: Data("Bitcoin seed".utf8), seed)
        guard Secp256k1.isValidPrivateKey(i.prefix(32)) else { throw HDKeyError.invalidSeed }
        key = Data(i.prefix(32))
        chainCode = Data(i.suffix(32))
    }

    private init(key: Data, chainCode: Data) {
        self.key = key
        self.chainCode = chainCode
    }

    func child(_ index: UInt32) throws -> HDPrivateKey {
        let head = index >= Self.hardened ? Data([0]) + key : try Secp256k1.publicKey(for: key)
        let i = Hash.hmacSHA512(key: chainCode, head + index.bigEndianBytes)
        return HDPrivateKey(key: try Secp256k1.addToPrivateKey(key, tweak: Data(i.prefix(32))),
                            chainCode: Data(i.suffix(32)))
    }

    func derive(_ path: [UInt32]) throws -> HDPrivateKey { try path.reduce(self) { try $0.child($1) } }

    var publicKey: HDPublicKey {
        get throws { HDPublicKey(key: try Secp256k1.publicKey(for: key), chainCode: chainCode) }
    }
}

/// A BIP32 public key. It can find a wallet's addresses but can't spend from them.
public struct HDPublicKey: Codable, Equatable, Sendable {
    public let key: Data
    public let chainCode: Data

    func child(_ index: UInt32) throws -> HDPublicKey {
        guard index < HDPrivateKey.hardened else { throw HDKeyError.hardenedFromPublic }
        let i = Hash.hmacSHA512(key: chainCode, key + index.bigEndianBytes)
        return HDPublicKey(key: try Secp256k1.addToPublicKey(key, tweak: Data(i.prefix(32))),
                           chainCode: Data(i.suffix(32)))
    }
}

/// Where a key sits inside the account: receiving addresses are on chain 0, change on chain 1.
public struct KeyPath: Codable, Hashable, Sendable {
    public let chain: UInt32
    public let index: UInt32

    public init(chain: UInt32, index: UInt32) {
        self.chain = chain
        self.index = index
    }
}

/// The spending keys of the wallet's account, m/44'/179'/0', the same one the Android wallet uses.
public struct AccountKeys {
    private let account: HDPrivateKey

    public init(mnemonic: Mnemonic, passphrase: String = "") throws {
        account = try HDPrivateKey(seed: mnemonic.seed(passphrase: passphrase))
            .derive([44, NewYorkCoin.bip44CoinType, 0].map { $0 | HDPrivateKey.hardened })
    }

    public var publicKey: HDPublicKey { get throws { try account.publicKey } }

    func privateKey(at path: KeyPath) throws -> Data { try account.derive([path.chain, path.index]).key }
}

extension UInt32 {
    var bigEndianBytes: Data { Data([24, 16, 8, 0].map { UInt8(truncatingIfNeeded: self >> $0) }) }
}
