import Foundation
#if canImport(CryptoKit)
import CryptoKit
#endif

/// The hash functions NewYorkCoin uses. SHA-2 comes from CryptoKit on Apple systems; the
/// portable versions exist so that the package's tests can also run on Linux.
public enum Hash {
    public static func sha256(_ data: Data) -> Data {
        #if canImport(CryptoKit)
        return Data(SHA256.hash(data: data))
        #else
        return PortableSHA2.sha256(data)
        #endif
    }

    public static func sha256d(_ data: Data) -> Data { sha256(sha256(data)) }

    /// RIPEMD160(SHA256(data)), the hash inside an address.
    public static func hash160(_ data: Data) -> Data { RIPEMD160.hash(sha256(data)) }

    static func hmacSHA512(key: Data, _ message: Data) -> Data {
        #if canImport(CryptoKit)
        return Data(HMAC<SHA512>.authenticationCode(for: message, using: SymmetricKey(data: key)))
        #else
        return PortableSHA2.hmacSHA512(key: key, message)
        #endif
    }

    /// PBKDF2-HMAC-SHA512 with a 64-byte result (one output block), as BIP39 needs it.
    static func pbkdf2SHA512(password: Data, salt: Data, rounds: Int) -> Data {
        #if canImport(CryptoKit)
        let key = SymmetricKey(data: password)
        func prf(_ message: Data) -> [UInt8] {
            Array(HMAC<SHA512>.authenticationCode(for: message, using: key))
        }
        #else
        func prf(_ message: Data) -> [UInt8] {
            Array(PortableSHA2.hmacSHA512(key: password, message))
        }
        #endif
        var block = prf(salt + Data([0, 0, 0, 1]))
        var result = block
        for _ in 1..<max(rounds, 1) {
            block = prf(Data(block))
            for i in 0..<result.count { result[i] ^= block[i] }
        }
        return Data(result)
    }
}

/// RIPEMD-160. CryptoKit doesn't have it.
enum RIPEMD160 {
    private static let r1: [Int] = [
        0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15,
        7, 4, 13, 1, 10, 6, 15, 3, 12, 0, 9, 5, 2, 14, 11, 8,
        3, 10, 14, 4, 9, 15, 8, 1, 2, 7, 0, 6, 13, 11, 5, 12,
        1, 9, 11, 10, 0, 8, 12, 4, 13, 3, 7, 15, 14, 5, 6, 2,
        4, 0, 5, 9, 7, 12, 2, 10, 14, 1, 3, 8, 11, 6, 15, 13,
    ]
    private static let r2: [Int] = [
        5, 14, 7, 0, 9, 2, 11, 4, 13, 6, 15, 8, 1, 10, 3, 12,
        6, 11, 3, 7, 0, 13, 5, 10, 14, 15, 8, 12, 4, 9, 1, 2,
        15, 5, 1, 3, 7, 14, 6, 9, 11, 8, 12, 2, 10, 0, 4, 13,
        8, 6, 4, 1, 3, 11, 15, 0, 5, 12, 2, 13, 9, 7, 10, 14,
        12, 15, 10, 4, 1, 5, 8, 7, 6, 2, 13, 14, 0, 3, 9, 11,
    ]
    private static let s1: [UInt32] = [
        11, 14, 15, 12, 5, 8, 7, 9, 11, 13, 14, 15, 6, 7, 9, 8,
        7, 6, 8, 13, 11, 9, 7, 15, 7, 12, 15, 9, 11, 7, 13, 12,
        11, 13, 6, 7, 14, 9, 13, 15, 14, 8, 13, 6, 5, 12, 7, 5,
        11, 12, 14, 15, 14, 15, 9, 8, 9, 14, 5, 6, 8, 6, 5, 12,
        9, 15, 5, 11, 6, 8, 13, 12, 5, 12, 13, 14, 11, 8, 5, 6,
    ]
    private static let s2: [UInt32] = [
        8, 9, 9, 11, 13, 15, 15, 5, 7, 7, 8, 11, 14, 14, 12, 6,
        9, 13, 15, 7, 12, 8, 9, 11, 7, 7, 12, 7, 6, 15, 13, 11,
        9, 7, 15, 11, 8, 6, 6, 14, 12, 13, 5, 14, 13, 13, 7, 5,
        15, 5, 8, 11, 14, 14, 6, 14, 6, 9, 12, 9, 12, 5, 15, 8,
        8, 5, 12, 9, 12, 5, 14, 6, 8, 13, 6, 5, 15, 13, 11, 11,
    ]
    private static let k1: [UInt32] = [0, 0x5a82_7999, 0x6ed9_eba1, 0x8f1b_bcdc, 0xa953_fd4e]
    private static let k2: [UInt32] = [0x50a2_8be6, 0x5c4d_d124, 0x6d70_3ef3, 0x7a6d_76e9, 0]

    private static func f(_ round: Int, _ x: UInt32, _ y: UInt32, _ z: UInt32) -> UInt32 {
        switch round {
        case 0: return x ^ y ^ z
        case 1: return (x & y) | (~x & z)
        case 2: return (x | ~y) ^ z
        case 3: return (x & z) | (y & ~z)
        default: return x ^ (y | ~z)
        }
    }

    private static func rotl(_ x: UInt32, _ n: UInt32) -> UInt32 { (x << n) | (x >> (32 - n)) }

    static func hash(_ data: Data) -> Data {
        var message = [UInt8](data)
        let bitLength = UInt64(message.count) * 8
        message.append(0x80)
        while message.count % 64 != 56 { message.append(0) }
        for i in 0..<8 { message.append(UInt8(truncatingIfNeeded: bitLength >> (8 * UInt64(i)))) }

        var h: [UInt32] = [0x6745_2301, 0xefcd_ab89, 0x98ba_dcfe, 0x1032_5476, 0xc3d2_e1f0]
        for start in stride(from: 0, to: message.count, by: 64) {
            let x = (0..<16).map { i -> UInt32 in
                let o = start + i * 4
                return UInt32(message[o]) | UInt32(message[o + 1]) << 8
                    | UInt32(message[o + 2]) << 16 | UInt32(message[o + 3]) << 24
            }
            var (a, b, c, d, e) = (h[0], h[1], h[2], h[3], h[4])
            var (aa, bb, cc, dd, ee) = (a, b, c, d, e)
            for j in 0..<80 {
                let round = j / 16
                var t = rotl(a &+ f(round, b, c, d) &+ x[r1[j]] &+ k1[round], s1[j]) &+ e
                (a, e, d, c, b) = (e, d, rotl(c, 10), b, t)
                t = rotl(aa &+ f(4 - round, bb, cc, dd) &+ x[r2[j]] &+ k2[round], s2[j]) &+ ee
                (aa, ee, dd, cc, bb) = (ee, dd, rotl(cc, 10), bb, t)
            }
            let t = h[1] &+ c &+ dd
            h[1] = h[2] &+ d &+ ee
            h[2] = h[3] &+ e &+ aa
            h[3] = h[4] &+ a &+ bb
            h[4] = h[0] &+ b &+ cc
            h[0] = t
        }
        var out = Data(capacity: 20)
        for word in h { for i in 0..<4 { out.append(UInt8(truncatingIfNeeded: word >> (8 * UInt32(i)))) } }
        return out
    }
}
