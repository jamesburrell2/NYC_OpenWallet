#if canImport(Network)
import XCTest
@testable import NYCWalletKit

/// Read-only checks against the public server. They run only when NYC_LIVE is set.
final class LiveServerTests: XCTestCase {
    override func setUpWithError() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["NYC_LIVE"] != nil, "set NYC_LIVE to run")
    }

    func testSyncWithThePublicServer() async throws {
        let transport = try XCTUnwrap(NetworkTransport(host: "electrum.paywith.nyc", port: 50002))
        let client = ElectrumClient(transport: transport)
        try await client.connect()
        let engine = WalletEngine(account: try AccountKeys(mnemonic: Mnemonic(phrase: CryptoTests.phrase)).publicKey)
        let snapshot = try await engine.sync(with: client)
        XCTAssertGreaterThan(snapshot.tipHeight, 13_328_000)
        let time = try await client.blockTime(height: snapshot.tipHeight)
        XCTAssertLessThan(abs(Double(time) - Date().timeIntervalSince1970), 6 * 3600)
        await client.disconnect()
    }

    /// The certificate names electrum.paywith.nyc, so reaching the same server by its bare number must fail.
    func testCertificateForAnotherNameIsRefused() async throws {
        let ip = try XCTUnwrap(ProcessInfo.processInfo.environment["NYC_LIVE_IP"])
        let client = ElectrumClient(transport: try XCTUnwrap(NetworkTransport(host: ip, port: 50002)))
        do {
            try await client.connect()
            XCTFail("the wrong certificate was accepted")
        } catch ElectrumError.connectionFailed(let reason) {
            print("refused as expected: \(reason)")
        }
    }
}
#endif
