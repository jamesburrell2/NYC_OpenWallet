#if os(Linux)
import Glibc
#else
import Darwin
#endif
import XCTest
@testable import NYCWalletKit

/// A plain TCP connection to a server on this machine, for tests only. The app always uses TLS.
private final class LocalTransport: ElectrumTransport, @unchecked Sendable {
    private let port: UInt16
    private var socketFD: Int32 = -1
    private let queue = DispatchQueue(label: "local.receive")

    init(port: UInt16) { self.port = port }

    func open() async throws {
        #if os(Linux)
        socketFD = socket(AF_INET, Int32(SOCK_STREAM.rawValue), 0)
        #else
        socketFD = socket(AF_INET, SOCK_STREAM, 0)
        #endif
        var address = sockaddr_in()
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        address.sin_addr.s_addr = inet_addr("127.0.0.1")
        let result = withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                connect(socketFD, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard result == 0 else { throw ElectrumError.connectionFailed("errno \(errno)") }
    }

    func send(_ data: Data) async throws {
        let bytes = [UInt8](data)
        guard write(socketFD, bytes, bytes.count) == bytes.count else { throw ElectrumError.notConnected }
    }

    func receive() async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            queue.async { [socketFD] in
                var buffer = [UInt8](repeating: 0, count: 65536)
                let count = read(socketFD, &buffer, buffer.count)
                if count > 0 { continuation.resume(returning: Data(buffer.prefix(count))) }
                else { continuation.resume(throwing: ElectrumError.notConnected) }
            }
        }
    }

    func close() { shutdown(socketFD, Int32(SHUT_RDWR)) }
}

/// Runs only from tools/regtest.py, which starts the node and the server and checks the result.
final class RegtestTests: XCTestCase {
    func testPayingOnAPrivateChain() async throws {
        let environment = ProcessInfo.processInfo.environment
        guard let port = environment["NYC_REGTEST_PORT"].flatMap(UInt16.init),
              let genesis = environment["NYC_REGTEST_GENESIS"],
              let reward = environment["NYC_REGTEST_REWARD"].flatMap(Int64.init),
              let recipient = try environment["NYC_REGTEST_RECIPIENT"].map({ try Address($0) }) else {
            throw XCTSkip("run by tools/regtest.py")
        }
        let client = ElectrumClient(transport: LocalTransport(port: port), genesisHash: genesis)
        try await client.connect()
        let keys = try AccountKeys(mnemonic: Mnemonic(phrase: CryptoTests.phrase))
        let engine = WalletEngine(account: try keys.publicKey)

        var snapshot = try await engine.sync(with: client)
        let deposits: Int64 = 350_50000001
        XCTAssertEqual(snapshot.tipHeight, 151)
        XCTAssertEqual(snapshot.available, Amount(deposits + reward))
        XCTAssertEqual(snapshot.activity.count, 4)
        XCTAssertEqual(snapshot.activity.last?.kind, .mined)
        XCTAssertTrue(snapshot.activity.allSatisfy { $0.date != nil })

        // Leave the big mining reward out, so that this payment needs two inputs and gives change.
        let small = snapshot.coins.filter { $0.amount.units != reward }
        let first = try Payment(to: recipient, amount: Amount(300_00000000), from: small,
                                changeTo: snapshot.changeAddress)
        XCTAssertEqual(first.coins.count, 2)
        snapshot = try await engine.broadcast(first.signed(with: keys), with: client)
        XCTAssertEqual(snapshot.total, Amount(deposits + reward - 300_00000000))

        // Then spend that unconfirmed change.
        let change = snapshot.coins.filter { $0.amount == first.change }
        XCTAssertEqual(change.count, 1)
        let second = try Payment(to: recipient, amount: Amount(25_000_000), from: change,
                                 changeTo: snapshot.changeAddress)
        snapshot = try await engine.broadcast(second.signed(with: keys), with: client)

        // The server must come to the same view on its own.
        for _ in 0..<60 {
            try await Task.sleep(nanoseconds: 500_000_000)
            snapshot = try await engine.sync(with: client)
            if await engine.state.localBroadcasts.isEmpty { break }
        }
        let left = await engine.state.localBroadcasts
        XCTAssertTrue(left.isEmpty, "the server never listed the payments")
        XCTAssertEqual(snapshot.total, Amount(deposits + reward - 300_25000000))
        await client.disconnect()
    }
}
