import XCTest
@testable import NYCWalletKit

/// Checks against published vectors and against values computed with an independent library
/// (Python's bip_utils).
final class CryptoTests: XCTestCase {
    static let phrase = "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon about"

    func testHashes() {
        XCTAssertEqual(Hash.sha256(Data("abc".utf8)).hex,
                       "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        // RFC 4231, test case 2
        XCTAssertEqual(Hash.hmacSHA512(key: Data("Jefe".utf8), Data("what do ya want for nothing?".utf8)).hex,
                       "164b7a7bfcf819e2e395fbe73b56e0a387bd64222e831fd610270cd7ea250554"
                           + "9758bf75c05a994a6d034f65f8f0e6fdcaeab1a34d4a6b4b636e070a38bce737")
        // From the RIPEMD-160 authors' page
        let ripemd = [
            "": "9c1185a5c5e9fc54612808977ee8f548b2258d31",
            "abc": "8eb208f7e05d987a9b044a8e98c6b087f15a0bfc",
            "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq": "12a053384a9c0c88e405a06c27dcf49ada62eb2b",
            String(repeating: "1234567890", count: 8): "9b752e45573d4b39f4dbd3323cab82bf63326bfb",
        ]
        for (text, digest) in ripemd { XCTAssertEqual(RIPEMD160.hash(Data(text.utf8)).hex, digest) }
    }

    func testMnemonicVectors() throws {
        // From the BIP39 reference vectors, which use the passphrase TREZOR.
        XCTAssertEqual(Mnemonic(entropy: Data(count: 16)).phrase, Self.phrase)
        XCTAssertEqual(try Mnemonic(phrase: Self.phrase).seed(passphrase: "TREZOR").hex,
                       "c55257c360c07c72029aebc1b53c05ed0362ada38ead3e3e9efa3708e53495531f09a6987599d18264c1e1c92f2cf"
                           + "141630c7a3c4ab7c81b2f001698e7463b04")
        XCTAssertEqual(Mnemonic(entropy: Data(repeating: 0xff, count: 32)).phrase,
                       String(repeating: "zoo ", count: 23) + "vote")
    }

    func testMnemonicRejectsMistakes() {
        XCTAssertThrowsError(try Mnemonic(phrase: "abandon about")) {
            XCTAssertEqual($0 as? MnemonicError, .wordCount(2))
        }
        XCTAssertThrowsError(try Mnemonic(phrase: String(repeating: "abandon ", count: 12))) {
            XCTAssertEqual($0 as? MnemonicError, .checksum)
        }
        XCTAssertThrowsError(try Mnemonic(phrase: String(repeating: "abandon ", count: 11) + "nycoin")) {
            XCTAssertEqual($0 as? MnemonicError, .unknownWord("nycoin"))
        }
        XCTAssertNoThrow(try Mnemonic(phrase: "  " + Self.phrase.uppercased().replacingOccurrences(of: " ", with: "\n ")))
    }

    func testGeneratedPhrasesAreValidAndDiffer() throws {
        let phrases = (0..<20).map { _ in Mnemonic.generate() }
        XCTAssertEqual(Set(phrases.map(\.phrase)).count, 20)
        for phrase in phrases {
            XCTAssertEqual(phrase.words.count, 24)
            XCTAssertEqual(try Mnemonic(phrase: phrase.phrase), phrase)
        }
    }

    func testAccountAddresses() throws {
        // The first address is also what the Android wallet's own code gives for this phrase.
        try check(Self.phrase, "", [
            KeyPath(chain: 0, index: 0): "RX7itEstNy571W2TQKvjF7igvcnLeGk2Wb",
            KeyPath(chain: 0, index: 1): "RQVZXYzmyrhRBK9bJ3kRMRq5fB3PHHNPvG",
            KeyPath(chain: 0, index: 19): "RQVUEzqtcgRRnpU7rfvVqrqMw5gCWUFRLh",
            KeyPath(chain: 1, index: 0): "RQXNqx7yDiWkafyp5w7FVNLzV69578iMyL",
            KeyPath(chain: 1, index: 7): "R9s9jwwyKYUSrUpCdVkNrKuHaY5FYu6mhQ",
        ])
        try check("citizen fever scale nurse brief round ski fiction car fitness pluck act", "Straße ①", [
            KeyPath(chain: 0, index: 0): "RBvzwbkcnUJtZkNGuxoB939uhA2W1LtEbF",
            KeyPath(chain: 1, index: 7): "RAMxRiymnypdNoW92FW76mVz81XnXNE9Ag",
        ])
    }

    private func check(_ phrase: String, _ passphrase: String, _ expected: [KeyPath: String]) throws {
        let keys = try AccountKeys(mnemonic: Mnemonic(phrase: phrase), passphrase: passphrase)
        var book = AddressBook(account: try keys.publicKey)
        for (path, address) in expected {
            XCTAssertEqual(try book.address(at: path).string, address)
            let fromPrivate = try Secp256k1.publicKey(for: keys.privateKey(at: path))
            XCTAssertEqual(Address(publicKey: fromPrivate).string, address)
        }
    }

    func testAddressParsing() throws {
        let hash = Data(0..<20)
        XCTAssertEqual(try Address("R9HDHYTuwAr3PyRkXrhYgwycrxC7Xja8zs").hash, hash)
        for script in ["9rSHsR8xxKEkKW8Tbv3SGBdiwnQGWZ4bdM", "MvaPQg5cFj92rWK4LW2zowoKpv8ZtuBncu"] {
            XCTAssertEqual(try Address(script).kind, .scriptHash)
            XCTAssertEqual(try Address(script).hash, hash)
        }
        func fails(_ text: String, _ error: AddressError, line: UInt = #line) {
            XCTAssertThrowsError(try Address(text), line: line) { XCTAssertEqual($0 as? AddressError, error, line: line) }
        }
        // Reddcoin, whose addresses also start with R, and Dogecoin
        fails("RYcpGemCeMJvDQZqZH2sB5FQVTT4EXBgMW", .otherCoin)
        fails("D597kHXGdkwkryF9oGhz9Bp1ypTpD1u99Z", .otherCoin)
        fails("R9HDHYTuwAr3PyRkXrhYgwycrxC7Xja8zt", .notAnAddress)
        fails("", .notAnAddress)
        fails("nyc1qw508d6qejxtdg4y5r3zarvary0c5xw7kxyz", .segwitNotActive)
        fails("NYC1QW508D6QEJXTDG4Y5R3ZARVARY0C5XW7KXYZ", .segwitNotActive)
    }

    func testAmounts() {
        XCTAssertEqual(Amount(text: "1250.5"), Amount(125_050_000_000))
        XCTAssertEqual(Amount(text: "0,00000001", decimalSeparator: ","), Amount(1))
        XCTAssertEqual(Amount(text: ".5"), Amount(50_000_000))
        XCTAssertEqual(Amount(text: "92233720368.54775807"), Amount(.max))
        for bad in ["", ".", "1,250", "1.2.3", "-1", "+1", "1e5", "0.000000001", "92233720368.54775808", "٣", "1 000"] {
            XCTAssertNil(Amount(text: bad), bad)
        }
        XCTAssertEqual(Amount(123_456_789_012_345_678).format(grouping: ",", decimal: "."), "1,234,567,890.12345678")
        XCTAssertEqual(Amount(-100_000_000).format(grouping: ",", decimal: "."), "-1")
        XCTAssertEqual(Amount(.max) + Amount(1), Amount(.max))
    }

    func testPaymentRequests() throws {
        let address = try Address("R9HDHYTuwAr3PyRkXrhYgwycrxC7Xja8zs")
        let request = PaymentRequest(address: address, amount: Amount(2_550_000_000), label: "Coffee & cake")
        XCTAssertEqual(request.uri, "newyorkcoin:R9HDHYTuwAr3PyRkXrhYgwycrxC7Xja8zs?amount=25.5&label=Coffee%20%26%20cake")
        XCTAssertEqual(try PaymentRequest(request.uri), request)
        XCTAssertEqual(try PaymentRequest(address.string), PaymentRequest(address: address))
        XCTAssertThrowsError(try PaymentRequest("bitcoin:" + address.string))
        XCTAssertThrowsError(try PaymentRequest("newyorkcoin:\(address.string)?req-lock=1"))
        XCTAssertThrowsError(try PaymentRequest("newyorkcoin:\(address.string)?amount=abc"))
    }

    func testTransactionParsing() throws {
        // Bitcoin's first payment, block 170
        let hex = "0100000001c997a5e56e104102fa209c6a852dd90660a20b2d9c352423edce25857fcd3704000000004847304402204e45e16932b8af"
            + "514961a1d3a1a25fdf3f4f7732e9d624c6c61548ab5fb8cd410220181522ec8eca07de4860a4acdd12909d831cc56cbbac4622082221"
            + "a8768d1d0901ffffffff0200ca9a3b00000000434104ae1a62fe09c5f51b13905f07f06b99a2f7159b2225f374cd378d71302fa28414e7"
            + "aab37397f554a7df5f142c21c1b7303b8a0626f1baded5c72a704f7e6cd84cac00286bee0000000043410411db93e1dcdb8a016b49840f"
            + "8c53bc1eb68a382e97b1482ecad7b148a6909a5cb2e0eaddfb84ccf9744464f82e160bfa9b8b64f9d4c03f999b8643f656b412a3ac00000000"
        let data = try XCTUnwrap(Data(hex: hex))
        let transaction = try Transaction(data)
        XCTAssertEqual(transaction.txid, "f4184fc596403b9d638783cf57adfe4c75c605f6356fbc91338530e9831e9e16")
        XCTAssertEqual(transaction.serialized, data)
        XCTAssertEqual(transaction.outputs.map(\.amount.units), [1_000_000_000, 4_000_000_000])
        for length in 0..<data.count { XCTAssertThrowsError(try Transaction(data.prefix(length))) }
        XCTAssertThrowsError(try Transaction(data + Data([0])))

        // The same transaction with a witness has the same id.
        let withWitness = data.prefix(4) + Data([0, 1]) + data[4..<(data.count - 4)] + Data([1, 2, 0xab, 0xcd]) + data.suffix(4)
        XCTAssertEqual(try Transaction(Data(withWitness)).txid, transaction.txid)
    }
}
