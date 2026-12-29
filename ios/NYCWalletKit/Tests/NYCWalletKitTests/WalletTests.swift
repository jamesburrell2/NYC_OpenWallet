import XCTest
@testable import NYCWalletKit

/// An Electrum server in memory, with a chain that the tests write themselves.
final class FakeServer: ElectrumTransport, @unchecked Sendable {
    private let lock = NSLock()
    private var outgoing: [Data] = []
    private var reader: CheckedContinuation<Data, Error>?
    private var closed = false

    var genesis = ElectrumClient.mainGenesisHash
    var tip = 1000
    var transactions: [String: (transaction: Transaction, height: Int)] = [:]
    /// Lets a test lie about a transaction's contents.
    var forged: [String: Transaction] = [:]
    var refusal: String?
    private(set) var calls: [String: Int] = [:]

    func add(_ transaction: Transaction, height: Int) {
        lock.withLock { transactions[transaction.txid] = (transaction, height) }
    }

    func count(_ method: String) -> Int { lock.withLock { calls[method] ?? 0 } }

    func open() async throws {}

    func close() {
        lock.withLock {
            closed = true
            reader?.resume(throwing: ElectrumError.notConnected)
            reader = nil
        }
    }

    func receive() async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            lock.withLock {
                if closed { continuation.resume(throwing: ElectrumError.notConnected) }
                else if !outgoing.isEmpty { continuation.resume(returning: outgoing.removeFirst()) }
                else { reader = continuation }
            }
        }
    }

    func push(_ value: JSONValue) {
        let line = try! JSONEncoder().encode(value) + Data([10])
        lock.withLock {
            // In two pieces, as a network may deliver it.
            outgoing += [line.prefix(line.count / 2), line.suffix(from: line.startIndex + line.count / 2)].map { Data($0) }
            if let waiting = reader {
                reader = nil
                waiting.resume(returning: outgoing.removeFirst())
            }
        }
    }

    func send(_ data: Data) async throws {
        let message = try JSONDecoder().decode(JSONValue.self, from: data)
        let method = message["method"]!.string!
        lock.withLock { calls[method, default: 0] += 1 }
        let parameter = message["params"]?.array?.first
        var reply: [String: JSONValue] = ["jsonrpc": .string("2.0"), "id": message["id"]!]
        switch method {
        case "server.version": reply["result"] = .array([.string("Fake"), .string("1.4")])
        case "server.features": reply["result"] = .object(["genesis_hash": .string(genesis)])
        case "blockchain.headers.subscribe": reply["result"] = .object(["height": .int(tip)])
        case "blockchain.scripthash.subscribe":
            let entries = history(parameter!.string!)
            reply["result"] = entries.isEmpty ? .null : .string(entries.map { "\($0.0):\($0.1)" }.joined())
        case "blockchain.scripthash.get_history":
            reply["result"] = .array(history(parameter!.string!).map {
                .object(["tx_hash": .string($0.0), "height": .int($0.1)])
            })
        case "blockchain.transaction.get":
            let txid = parameter!.string!
            reply["result"] = .string((forged[txid] ?? transactions[txid]!.transaction).serialized.hex)
        case "blockchain.block.header":
            let time = UInt32(1_700_000_000 + parameter!.int! * 30)
            let bytes = Data((0..<4).map { UInt8(truncatingIfNeeded: time >> (8 * UInt32($0))) })
            // A merge-mined header is longer than 80 bytes.
            reply["result"] = .string((Data(count: 68) + bytes + Data(count: 8) + Data(count: 300)).hex)
        case "blockchain.transaction.broadcast":
            if let refusal {
                reply["error"] = .object(["code": .int(1), "message": .string(refusal)])
            } else {
                let transaction = try Transaction(Data(hex: parameter!.string!)!)
                add(transaction, height: 0)
                reply["result"] = .string(transaction.txid)
            }
        default: reply["error"] = .object(["message": .string("unknown method")])
        }
        push(.object(reply))
    }

    private func history(_ scriptHash: String) -> [(String, Int)] {
        lock.withLock {
            transactions.filter { _, item in
                item.transaction.outputs.contains { Self.name($0.script) == scriptHash }
                    || item.transaction.inputs.contains { input in
                        guard let previous = transactions[input.previousTxid]?.transaction else { return false }
                        return Self.name(previous.outputs[Int(input.previousIndex)].script) == scriptHash
                    }
            }.map { ($0.key, $0.value.height) }.sorted { $0.0 < $1.0 }
        }
    }

    private static func name(_ script: Data) -> String { Data(Hash.sha256(script).reversed()).hex }
}

final class WalletTests: XCTestCase {
    let keys = try! AccountKeys(mnemonic: Mnemonic(phrase: CryptoTests.phrase))
    let stranger = try! Address("R9HDHYTuwAr3PyRkXrhYgwycrxC7Xja8zs")

    func address(_ chain: UInt32, _ index: UInt32) -> Address {
        var book = AddressBook(account: try! keys.publicKey)
        return try! book.address(at: KeyPath(chain: chain, index: index))
    }

    /// A payment from outside the wallet. `salt` makes its id unique.
    func deposit(_ units: Int64, to address: Address, salt: UInt8, coinbase: Bool = false) -> Transaction {
        Transaction(version: 1, inputs: [.init(previousHash: Data(repeating: coinbase ? 0 : salt, count: 32),
                                               previousIndex: coinbase ? .max : 0, script: Data([1, salt]), sequence: .max)],
                    outputs: [.init(amount: Amount(5), script: stranger.script),
                              .init(amount: Amount(units), script: address.script)], lockTime: 0)
    }

    func connect(_ server: FakeServer) async throws -> ElectrumClient {
        let client = ElectrumClient(transport: server, timeout: 5)
        try await client.connect()
        return client
    }

    func testSyncFindsMoneyBeyondTheFirstTwentyAddresses() async throws {
        let server = FakeServer()
        server.add(deposit(100, to: address(0, 0), salt: 1), height: 10)
        server.add(deposit(200, to: address(0, 19), salt: 2), height: 11)
        server.add(deposit(400, to: address(0, 38), salt: 3), height: 12)
        server.add(deposit(800, to: address(1, 5), salt: 4), height: 13)
        server.add(deposit(1600, to: address(0, 59), salt: 5), height: 14) // past the gap, as on Android
        let engine = WalletEngine(account: try keys.publicKey)
        let snapshot = try await engine.sync(with: connect(server))
        XCTAssertEqual(snapshot.available, Amount(1500))
        XCTAssertEqual(snapshot.receiveAddress, address(0, 39))
        XCTAssertEqual(snapshot.changeAddress, address(1, 6))
        XCTAssertEqual(snapshot.activity.map(\.change.units), [800, 400, 200, 100])
        XCTAssertEqual(snapshot.activity[0].confirmations, 988)
        XCTAssertEqual(snapshot.activity[0].date, Date(timeIntervalSince1970: 1_700_000_390))
    }

    func testUnconfirmedAndImmatureMoneyIsNotSpendable() async throws {
        let server = FakeServer()
        server.add(deposit(100, to: address(0, 0), salt: 1), height: 0)
        server.add(deposit(200, to: address(0, 1), salt: 2, coinbase: true), height: 902)
        server.add(deposit(400, to: address(0, 2), salt: 3, coinbase: true), height: 901)
        let engine = WalletEngine(account: try keys.publicKey)
        let snapshot = try await engine.sync(with: connect(server))
        XCTAssertEqual([snapshot.pending, snapshot.maturing, snapshot.available].map(\.units), [100, 200, 400])
        XCTAssertEqual(snapshot.coins.map(\.amount.units), [400])
    }

    func testSendingAndSyncingAgain() async throws {
        let server = FakeServer()
        server.add(deposit(100, to: address(0, 0), salt: 1), height: 10)
        server.add(deposit(200, to: address(0, 1), salt: 2), height: 11)
        let engine = WalletEngine(account: try keys.publicKey)
        let client = try await connect(server)
        let before = try await engine.sync(with: client)
        let payment = try Payment(to: stranger, amount: Amount(250), from: before.coins, changeTo: before.changeAddress)
        let signed = try payment.signed(with: keys)
        XCTAssertEqual(signed.outputs.reduce(.zero) { $0 + $1.amount }, Amount(300), "nothing may be lost as a fee")

        let sent = try await engine.broadcast(signed, with: client)
        XCTAssertEqual(sent.total, Amount(50))
        XCTAssertEqual(sent.available, Amount(50), "our own change can be spent at once")
        XCTAssertEqual(sent.changeAddress, address(1, 1))
        XCTAssertEqual(sent.activity[0].kind, .sent)
        XCTAssertEqual(sent.activity[0].change, Amount(-250))
        XCTAssertEqual(sent.activity[0].recipients, [stranger.string])

        let histories = server.count("blockchain.scripthash.get_history")
        let fetched = server.count("blockchain.transaction.get")
        let after = try await engine.sync(with: client)
        XCTAssertEqual(after.total, Amount(50))
        XCTAssertEqual(server.count("blockchain.scripthash.get_history") - histories, 3, "only changed addresses")
        XCTAssertEqual(server.count("blockchain.transaction.get"), fetched)

        // The state survives being saved.
        let state = await engine.state
        let restored = try JSONDecoder().decode(WalletState.self, from: JSONEncoder().encode(state))
        let reopened = try await WalletEngine(account: try keys.publicKey, state: restored).snapshot()
        XCTAssertEqual(reopened, after)
    }

    func testRefusedPaymentChangesNothing() async throws {
        let server = FakeServer()
        server.add(deposit(100, to: address(0, 0), salt: 1), height: 10)
        server.refusal = "min relay fee not met"
        let engine = WalletEngine(account: try keys.publicKey)
        let client = try await connect(server)
        let before = try await engine.sync(with: client)
        let signed = try Payment(to: stranger, amount: Amount(100), from: before.coins, changeTo: before.changeAddress)
            .signed(with: keys)
        do {
            _ = try await engine.broadcast(signed, with: client)
            XCTFail("should have been refused")
        } catch { XCTAssertEqual(error as? ElectrumError, .server("min relay fee not met")) }
        let after = try await engine.snapshot()
        XCTAssertEqual(after, before)
    }

    func testForgedTransactionIsRejected() async throws {
        let server = FakeServer()
        let real = deposit(100, to: address(0, 0), salt: 1)
        server.add(real, height: 10)
        server.forged[real.txid] = deposit(5000, to: address(0, 0), salt: 1)
        let engine = WalletEngine(account: try keys.publicKey)
        do {
            _ = try await engine.sync(with: connect(server))
            XCTFail("should have been rejected")
        } catch { XCTAssertEqual(error as? ElectrumError, .unexpectedAnswer) }
    }

    func testWrongNetworkIsRejected() async throws {
        let server = FakeServer()
        server.genesis = "000000000019d6689c085ae165831e934ff763ae46a2a6c172b3f1b60a8ce26f"
        do {
            _ = try await connect(server)
            XCTFail("should have been rejected")
        } catch { XCTAssertEqual(error as? ElectrumError, .wrongNetwork) }
    }

    func testEventsAndDisconnection() async throws {
        let server = FakeServer()
        let client = try await connect(server)
        server.push(.object(["method": .string("blockchain.headers.subscribe"),
                             "params": .array([.object(["height": .int(1001)])])]))
        server.push(.object(["method": .string("blockchain.scripthash.subscribe"),
                             "params": .array([.string("ab"), .string("cd")])]))
        var events: [ElectrumClient.Event] = []
        for await event in client.events {
            events.append(event)
            if event == .addressChanged { server.close() }
        }
        XCTAssertEqual(events, [.newBlock(height: 1001), .addressChanged, .disconnected])
        do {
            _ = try await client.tipHeight()
            XCTFail("should have failed")
        } catch { XCTAssertEqual(error as? ElectrumError, .notConnected) }
    }

    func testCoinSelection() throws {
        func coins(_ amounts: [Int64]) -> [Coin] {
            amounts.enumerated().map { i, units in
                Coin(txid: String(format: "%064x", i + 1), index: 0, amount: Amount(units),
                     path: KeyPath(chain: 0, index: 0), address: address(0, 0))
            }
        }
        let change = address(1, 0)
        let exact = try Payment(to: stranger, amount: Amount(9), from: coins([1, 5, 4]), changeTo: change)
        XCTAssertEqual(exact.coins.map(\.amount.units), [5, 4])
        XCTAssertEqual(exact.transaction.outputs.count, 1, "no empty change output")

        func fails(_ amount: Int64, _ list: [Coin], _ expected: PaymentError, line: UInt = #line) {
            XCTAssertThrowsError(try Payment(to: stranger, amount: Amount(amount), from: list, changeTo: change), line: line) {
                XCTAssertEqual($0 as? PaymentError, expected, line: line)
            }
        }
        fails(0, coins([1]), .zeroAmount)
        fails(11, coins([1, 5, 4]), .insufficientFunds(available: Amount(10)))
        fails(101, coins(Array(repeating: 1, count: 150)), .tooManyCoins(largestPayment: Amount(100)))

        let wrongKeys = try AccountKeys(mnemonic: Mnemonic(phrase: CryptoTests.phrase), passphrase: "other")
        XCTAssertThrowsError(try exact.signed(with: wrongKeys)) { XCTAssertEqual($0 as? PaymentError, .wrongKeys) }
    }
}
