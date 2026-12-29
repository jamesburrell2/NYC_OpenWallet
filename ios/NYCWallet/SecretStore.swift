import Foundation
import LocalAuthentication
import NYCWalletKit
import Security

/// The recovery phrase, as it is kept in the keychain.
struct WalletSecret: Codable {
    let phrase: String
    let passphrase: String

    func keys() throws -> AccountKeys {
        try AccountKeys(mnemonic: Mnemonic(phrase: phrase), passphrase: passphrase)
    }
}

enum SecretStoreError: LocalizedError {
    case noPasscode
    case cancelled
    case keychain(OSStatus)

    var errorDescription: String? {
        switch self {
        case .noPasscode:
            return "Set a passcode for this iPhone first (Settings, then Face ID & Passcode). It protects your coins."
        case .cancelled: return "Cancelled."
        case .keychain(let status): return "The keychain refused the request (code \(status))."
        }
    }
}

/// Keeps the recovery phrase in the iPhone's keychain. Reading it back always takes Face ID, Touch ID or
/// the passcode. It never leaves this iPhone: it isn't in iCloud and isn't restored from a backup.
enum SecretStore {
    private static let service = "nyc.paywith.wallet"

    static func save(_ secret: WalletSecret) throws {
        var protection: [CFString: Any] = [kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        #if !targetEnvironment(simulator)
        guard LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else {
            throw SecretStoreError.noPasscode
        }
        guard let access = SecAccessControlCreateWithFlags(
            nil, kSecAttrAccessibleWhenUnlockedThisDeviceOnly, .userPresence, nil
        ) else { throw SecretStoreError.keychain(errSecParam) }
        protection = [kSecAttrAccessControl: access]
        #endif
        try write("secret", JSONEncoder().encode(secret), protection)
    }

    /// Asks for Face ID, Touch ID or the passcode, then reads the phrase.
    static func load(reason: String) async throws -> WalletSecret {
        let context = LAContext()
        context.localizedReason = reason
        // The keychain call waits for the person, so keep it off the main thread.
        return try await Task.detached(priority: .userInitiated) {
            guard let data = try read("secret", [kSecUseAuthenticationContext: context]) else {
                throw SecretStoreError.keychain(errSecItemNotFound)
            }
            return try JSONDecoder().decode(WalletSecret.self, from: data)
        }.value
    }

    /// The account's public key shows balances without unlocking anything.
    static func saveAccount(_ account: HDPublicKey) throws {
        try write("account", JSONEncoder().encode(account),
                  [kSecAttrAccessible: kSecAttrAccessibleWhenUnlockedThisDeviceOnly])
    }

    static func loadAccount() throws -> HDPublicKey? {
        try read("account", [:]).map { try JSONDecoder().decode(HDPublicKey.self, from: $0) }
    }

    static func deleteAll() {
        SecItemDelete([kSecClass: kSecClassGenericPassword, kSecAttrService: service] as CFDictionary)
    }

    private static func query(_ account: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: service, kSecAttrAccount: account]
    }

    private static func write(_ account: String, _ data: Data, _ protection: [CFString: Any]) throws {
        SecItemDelete(query(account) as CFDictionary)
        let item = query(account).merging(protection) { $1 }.merging([kSecValueData: data]) { $1 }
        let status = SecItemAdd(item as CFDictionary, nil)
        guard status == errSecSuccess else { throw SecretStoreError.keychain(status) }
    }

    private static func read(_ account: String, _ extra: [CFString: Any]) throws -> Data? {
        var result: CFTypeRef?
        let request = query(account).merging(extra) { $1 }.merging([kSecReturnData: true]) { $1 }
        let status = SecItemCopyMatching(request as CFDictionary, &result)
        switch status {
        case errSecSuccess: return result as? Data
        case errSecItemNotFound: return nil
        case errSecUserCanceled: throw SecretStoreError.cancelled
        default: throw SecretStoreError.keychain(status)
        }
    }
}
