import Foundation

public enum MnemonicError: Error, Equatable {
    case wordCount(Int)
    case unknownWord(String)
    case checksum
}

/// A BIP39 recovery phrase, the same kind the Android OpenWallet uses.
public struct Mnemonic: Equatable, Sendable {
    public let words: [String]

    public var phrase: String { words.joined(separator: " ") }

    /// Checks the words and their checksum. Case and extra spaces don't matter.
    public init(phrase: String) throws {
        let words = phrase.lowercased().split(whereSeparator: \.isWhitespace).map(String.init)
        guard [12, 15, 18, 21, 24].contains(words.count) else { throw MnemonicError.wordCount(words.count) }
        var bits: [Bool] = []
        for word in words {
            guard let index = Self.index[word] else { throw MnemonicError.unknownWord(word) }
            for shift in (0..<11).reversed() { bits.append(index >> shift & 1 == 1) }
        }
        let checksumLength = bits.count / 33
        let entropy = Self.pack(bits.dropLast(checksumLength))
        guard Self.checksum(of: entropy) == Array(bits.suffix(checksumLength)) else { throw MnemonicError.checksum }
        self.words = words
    }

    public init(entropy: Data) {
        precondition([16, 20, 24, 28, 32].contains(entropy.count))
        let bits = Self.unpack(entropy) + Self.checksum(of: entropy)
        words = stride(from: 0, to: bits.count, by: 11).map { start in
            BIP39Words.english[bits[start..<start + 11].reduce(0) { $0 << 1 | ($1 ? 1 : 0) }]
        }
    }

    /// A new phrase from the system's secure random generator. 32 bytes give 24 words.
    public static func generate(entropyBytes: Int = 32) -> Mnemonic {
        var rng = SystemRandomNumberGenerator()
        return Mnemonic(entropy: Data((0..<entropyBytes).map { _ in UInt8.random(in: .min ... .max, using: &rng) }))
    }

    /// The 64-byte wallet seed. The passphrase is the optional BIP39 "extra word".
    public func seed(passphrase: String = "") -> Data {
        Hash.pbkdf2SHA512(
            password: Data(phrase.decomposedStringWithCompatibilityMapping.utf8),
            salt: Data(("mnemonic" + passphrase).decomposedStringWithCompatibilityMapping.utf8),
            rounds: 2048
        )
    }

    public static func isWord(_ word: String) -> Bool { index[word.lowercased()] != nil }

    private static let index: [String: Int] =
        Dictionary(uniqueKeysWithValues: BIP39Words.english.enumerated().map { ($1, $0) })

    private static func checksum(of entropy: Data) -> [Bool] {
        Array(unpack(Hash.sha256(entropy)).prefix(entropy.count / 4))
    }

    private static func unpack(_ data: Data) -> [Bool] {
        data.flatMap { byte in (0..<8).reversed().map { byte >> $0 & 1 == 1 } }
    }

    private static func pack(_ bits: ArraySlice<Bool>) -> Data {
        let bits = Array(bits)
        return Data(stride(from: 0, to: bits.count, by: 8).map { start in
            bits[start..<start + 8].reduce(UInt8(0)) { $0 << 1 | ($1 ? 1 : 0) }
        })
    }
}
