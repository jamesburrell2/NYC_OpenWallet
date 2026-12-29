import CSecp256k1
import Foundation

enum Secp256k1Error: Error { case invalidKey, signingFailed }

/// A small wrapper around libsecp256k1.
enum Secp256k1 {
    /// Created once, blinded with random data, and only read afterwards, which libsecp256k1
    /// allows from any thread.
    private static let context: OpaquePointer = {
        let context = secp256k1_context_create(UInt32(SECP256K1_CONTEXT_NONE))!
        var rng = SystemRandomNumberGenerator()
        let seed = (0..<32).map { _ in UInt8.random(in: .min ... .max, using: &rng) }
        precondition(secp256k1_context_randomize(context, seed) == 1)
        return context
    }()

    static func isValidPrivateKey(_ key: Data) -> Bool {
        key.count == 32 && secp256k1_ec_seckey_verify(context, [UInt8](key)) == 1
    }

    /// The compressed public key of a private key.
    static func publicKey(for privateKey: Data) throws -> Data {
        guard isValidPrivateKey(privateKey) else { throw Secp256k1Error.invalidKey }
        var point = secp256k1_pubkey()
        guard secp256k1_ec_pubkey_create(context, &point, [UInt8](privateKey)) == 1 else {
            throw Secp256k1Error.invalidKey
        }
        return serialize(&point)
    }

    static func addToPrivateKey(_ key: Data, tweak: Data) throws -> Data {
        guard key.count == 32, tweak.count == 32 else { throw Secp256k1Error.invalidKey }
        var out = [UInt8](key)
        guard secp256k1_ec_seckey_tweak_add(context, &out, [UInt8](tweak)) == 1 else {
            throw Secp256k1Error.invalidKey
        }
        return Data(out)
    }

    static func addToPublicKey(_ key: Data, tweak: Data) throws -> Data {
        guard tweak.count == 32 else { throw Secp256k1Error.invalidKey }
        var point = try parse(key)
        guard secp256k1_ec_pubkey_tweak_add(context, &point, [UInt8](tweak)) == 1 else {
            throw Secp256k1Error.invalidKey
        }
        return serialize(&point)
    }

    /// A low-S, DER-encoded signature with an RFC 6979 nonce. It is checked before it is returned.
    static func sign(hash: Data, privateKey: Data) throws -> Data {
        guard hash.count == 32, isValidPrivateKey(privateKey) else { throw Secp256k1Error.invalidKey }
        var signature = secp256k1_ecdsa_signature()
        guard secp256k1_ecdsa_sign(context, &signature, [UInt8](hash), [UInt8](privateKey), nil, nil) == 1 else {
            throw Secp256k1Error.signingFailed
        }
        var der = [UInt8](repeating: 0, count: 72)
        var length = der.count
        guard secp256k1_ecdsa_signature_serialize_der(context, &der, &length, &signature) == 1 else {
            throw Secp256k1Error.signingFailed
        }
        let result = Data(der.prefix(length))
        guard verify(signature: result, hash: hash, publicKey: try publicKey(for: privateKey)) else {
            throw Secp256k1Error.signingFailed
        }
        return result
    }

    static func verify(signature: Data, hash: Data, publicKey: Data) -> Bool {
        guard hash.count == 32, var point = try? parse(publicKey) else { return false }
        var parsed = secp256k1_ecdsa_signature()
        guard secp256k1_ecdsa_signature_parse_der(context, &parsed, [UInt8](signature), signature.count) == 1 else {
            return false
        }
        return secp256k1_ecdsa_verify(context, &parsed, [UInt8](hash), &point) == 1
    }

    private static func parse(_ key: Data) throws -> secp256k1_pubkey {
        var point = secp256k1_pubkey()
        guard secp256k1_ec_pubkey_parse(context, &point, [UInt8](key), key.count) == 1 else {
            throw Secp256k1Error.invalidKey
        }
        return point
    }

    private static func serialize(_ point: inout secp256k1_pubkey) -> Data {
        var out = [UInt8](repeating: 0, count: 33)
        var length = out.count
        secp256k1_ec_pubkey_serialize(context, &out, &length, &point, UInt32(SECP256K1_EC_COMPRESSED))
        return Data(out)
    }
}
