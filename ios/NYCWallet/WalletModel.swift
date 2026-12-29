import Foundation
import LocalAuthentication
import NYCWalletKit
import SwiftUI

struct ServerAddress: Equatable {
    static let standard = ServerAddress(host: "electrum.paywith.nyc", port: 50002)

    var host: String
    var port: Int

    static var saved: ServerAddress {
        let defaults = UserDefaults.standard
        guard let host = defaults.string(forKey: "serverHost"), !host.isEmpty else { return .standard }
        return ServerAddress(host: host, port: defaults.integer(forKey: "serverPort"))
    }

    func save() {
        UserDefaults.standard.set(host, forKey: "serverHost")
        UserDefaults.standard.set(port, forKey: "serverPort")
    }
}

@MainActor
final class WalletModel: ObservableObject {
    enum Connection: Equatable { case connecting, syncing, online, offline(String) }

    enum SendError: LocalizedError {
        case notConnected
        case refused(String)
        case unknownOutcome
        case wrongWallet

        var errorDescription: String? {
            switch self {
            case .notConnected: return "Not connected. Nothing was sent."
            case .refused(let reason): return "The network refused the payment, so nothing was sent. (\(reason))"
            case .unknownOutcome:
                return "The connection dropped, so the payment may or may not have gone out. "
                    + "It's safe to tap Send again on this screen: it is the same payment and can't go out twice."
            case .wrongWallet: return "The recovery phrase doesn't match this wallet. Nothing was sent."
            }
        }
    }

    @Published private(set) var hasWallet = false
    @Published private(set) var snapshot: WalletSnapshot?
    @Published private(set) var connection = Connection.connecting
    @Published private(set) var isLocked = false
    @Published private(set) var server = ServerAddress.saved
    @Published var startupError: String?
    /// A payment link that was opened from another app.
    @Published var incomingRequest: PaymentRequest?
    @AppStorage("requireUnlock") var requireUnlock = false

    private var account: HDPublicKey?
    private var engine: WalletEngine?
    private var client: ElectrumClient?
    private var connectionTask: Task<Void, Never>?

    private static let stateFile = URL.applicationSupportDirectory.appending(path: "wallet-state.json")

    init() {
        #if DEBUG
        if CommandLine.arguments.contains("-reset") { erase() }
        #endif
        do {
            if let account = try SecretStore.loadAccount() { open(account) }
        } catch {
            startupError = error.localizedDescription
        }
        isLocked = hasWallet && requireUnlock
    }

    // MARK: The wallet

    /// Saves a new or restored phrase and opens its wallet.
    func save(_ secret: WalletSecret) throws {
        let account = try secret.keys().publicKey
        try SecretStore.save(secret)
        try SecretStore.saveAccount(account)
        try? FileManager.default.removeItem(at: Self.stateFile)
        open(account)
        connect()
    }

    func erase() {
        disconnect()
        SecretStore.deleteAll()
        try? FileManager.default.removeItem(at: Self.stateFile)
        requireUnlock = false
        account = nil
        engine = nil
        snapshot = nil
        hasWallet = false
        isLocked = false
    }

    private func open(_ account: HDPublicKey) {
        let state = (try? Data(contentsOf: Self.stateFile))
            .flatMap { try? JSONDecoder().decode(WalletState.self, from: $0) } ?? WalletState()
        let engine = WalletEngine(account: account, state: state)
        self.account = account
        self.engine = engine
        hasWallet = true
        Task {
            guard let first = try? await engine.snapshot(), self.engine === engine, snapshot == nil else { return }
            snapshot = first
        }
    }

    private func saveState(of engine: WalletEngine) async {
        let state = await engine.state
        guard self.engine === engine, let data = try? JSONEncoder().encode(state) else { return }
        try? FileManager.default.createDirectory(at: .applicationSupportDirectory, withIntermediateDirectories: true)
        try? data.write(to: Self.stateFile, options: [.atomic, .completeFileProtection])
        // It can be rebuilt from the network, so it doesn't belong in a backup.
        var file = Self.stateFile
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try? file.setResourceValues(values)
    }

    // MARK: Locking

    func lock() { if hasWallet && requireUnlock { isLocked = true } }

    func unlock() async {
        guard isLocked else { return }
        let context = LAContext()
        // Without a passcode there is nothing to check. Spending still needs one.
        guard context.canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) else {
            isLocked = false
            return
        }
        if (try? await context.evaluatePolicy(.deviceOwnerAuthentication,
                                              localizedReason: "Open your wallet")) == true { isLocked = false }
    }

    // MARK: The server

    func use(_ server: ServerAddress) {
        server.save()
        self.server = server
        disconnect()
        connect()
    }

    /// Starts connecting, and keeps reconnecting until `disconnect`.
    func connect() {
        guard connectionTask == nil, let engine else { return }
        connectionTask = Task {
            var delay: UInt64 = 2
            while !Task.isCancelled {
                connection = .connecting
                do {
                    try await stayConnected(engine)
                    delay = 2
                } catch {
                    if Task.isCancelled { return }
                    connection = .offline(Self.describe(error))
                }
                try? await Task.sleep(nanoseconds: delay * 1_000_000_000)
                delay = min(delay * 2, 60)
            }
        }
    }

    func disconnect() {
        connectionTask?.cancel()
        connectionTask = nil
        if let client { Task { await client.disconnect() } }
        client = nil
    }

    /// Pull to refresh.
    func refresh() async {
        guard let client, let engine, connection == .online else {
            disconnect()
            connect()
            return
        }
        try? await sync(engine, client)
    }

    /// Returns when the server hangs up; throws if it couldn't be used.
    private func stayConnected(_ engine: WalletEngine) async throws {
        guard let transport = NetworkTransport(host: server.host, port: server.port) else {
            throw ElectrumError.connectionFailed("That isn't a valid server address.")
        }
        let client = ElectrumClient(transport: transport)
        try await client.connect()
        guard !Task.isCancelled else { return await client.disconnect() }
        self.client = client
        defer {
            if self.client === client { self.client = nil }
            Task { await client.disconnect() }
        }
        connection = .syncing
        try await sync(engine, client)
        guard !Task.isCancelled else { return }
        connection = .online

        var pendingSync: Task<Void, Error>?
        defer { pendingSync?.cancel() }
        for await event in client.events {
            if Task.isCancelled { return }
            switch event {
            case .newBlock(let height):
                await engine.setTip(height)
                await publish(engine)
            case .addressChanged:
                // Several addresses usually change at once: wait a moment and sync for all of them.
                pendingSync?.cancel()
                pendingSync = Task {
                    try await Task.sleep(nanoseconds: 400_000_000)
                    // Not cancelled once it has started.
                    Task { try? await self.sync(engine, client) }
                }
            case .disconnected: connection = .offline("The server closed the connection.")
            }
        }
    }

    private func sync(_ engine: WalletEngine, _ client: ElectrumClient) async throws {
        let result = try await engine.sync(with: client)
        guard self.engine === engine else { return }
        snapshot = result
        await saveState(of: engine)
    }

    private func publish(_ engine: WalletEngine) async {
        guard let result = try? await engine.snapshot(), self.engine === engine else { return }
        snapshot = result
    }

    // MARK: Paying

    /// Unlocks the keys, signs the payment and sends it. Returns the transaction's id.
    func send(_ payment: Payment) async throws -> String {
        guard let engine, let account, client != nil else { throw SendError.notConnected }
        let secret = try await SecretStore.load(reason: "Send \(payment.amount.display) NYC")
        let transaction = try await Task.detached(priority: .userInitiated) {
            let keys = try secret.keys()
            guard try keys.publicKey == account else { throw SendError.wrongWallet }
            return try payment.signed(with: keys)
        }.value
        // Face ID may have put the app in the background for a moment, so look the client up again.
        guard let client = await connectedClient() else { throw SendError.notConnected }
        do {
            snapshot = try await engine.broadcast(transaction, with: client)
        } catch ElectrumError.server(let reason) {
            throw SendError.refused(reason)
        } catch {
            throw SendError.unknownOutcome
        }
        await saveState(of: engine)
        return transaction.txid
    }

    private func connectedClient() async -> ElectrumClient? {
        for _ in 0..<50 {
            if let client, connection == .online { return client }
            try? await Task.sleep(nanoseconds: 200_000_000)
        }
        return nil
    }

    private static func describe(_ error: Error) -> String {
        switch error as? ElectrumError {
        case .timedOut: return "The server didn't answer in time."
        case .wrongNetwork: return "That server isn't on the NewYorkCoin network."
        case .connectionFailed(let reason): return reason
        case .server(let reason): return "The server reported a problem: \(reason)"
        case .unexpectedAnswer: return "The server gave an answer that doesn't check out."
        case .notConnected, nil: return "The connection was lost."
        }
    }
}

extension Amount {
    /// For reading: grouped the way the iPhone's region does it.
    var display: String {
        format(grouping: Locale.current.groupingSeparator ?? ",", decimal: Self.separator)
    }

    /// For an amount field, without grouping.
    var editable: String { plain(decimalSeparator: Self.separator) }

    /// Reads an amount field. Some keyboards type digits of another script.
    init?(typed text: String) {
        let digits = text.map { character in character.wholeNumberValue.map(String.init) ?? String(character) }
        self.init(text: digits.joined(), decimalSeparator: Self.separator)
    }

    private static var separator: String { Locale.current.decimalSeparator ?? "." }
}
