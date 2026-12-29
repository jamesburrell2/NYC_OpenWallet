import Foundation

/// Keeps a wallet's state up to date with a server. It holds the account's public key only.
public actor WalletEngine {
    /// How many unused addresses in a row to check, the same as the Android wallet (BIP44).
    static let gapLimit: UInt32 = 20
    /// Stops a dishonest server from making the search go on forever.
    private static let maxAddresses: UInt32 = 20_000
    private static let parallelRequests = 8
    /// How long to trust a payment the server accepted but doesn't list.
    private static let localBroadcastLife: TimeInterval = 600

    public private(set) var state: WalletState
    private var addresses: AddressBook

    public init(account: HDPublicKey, state: WalletState = WalletState()) {
        self.state = state
        addresses = AddressBook(account: account)
    }

    public func snapshot() throws -> WalletSnapshot { try state.snapshot(addresses: &addresses) }

    public func setTip(_ height: Int) { state.tipHeight = height }

    /// Finds the wallet's addresses, reads their histories and fetches the transactions in them.
    @discardableResult
    public func sync(with client: ElectrumClient) async throws -> WalletSnapshot {
        let tip = try await client.tipHeight()
        var histories: [KeyPath: WalletState.AddressHistory] = [:]
        for chain: UInt32 in 0...1 {
            var next: UInt32 = 0
            var end = Self.gapLimit
            while next < end {
                let batch = try (next..<end).map { index in
                    let path = KeyPath(chain: chain, index: index)
                    return (path, try addresses.address(at: path), state.histories[path])
                }
                let found = try await Self.inParallel(batch) { path, address, known in
                    guard let status = try await client.subscribe(address) else {
                        return (path, WalletState.AddressHistory(status: "", entries: []))
                    }
                    if let known, known.status == status { return (path, known) }
                    return (path, .init(status: status, entries: try await client.history(address)))
                }
                next = end
                for (path, history) in found {
                    histories[path] = history
                    if !history.entries.isEmpty { end = max(end, path.index + 1 + Self.gapLimit) }
                }
                if end > Self.maxAddresses { throw ElectrumError.unexpectedAnswer }
            }
        }

        let entries = histories.values.flatMap(\.entries)
        let listed = Set(entries.map(\.txid))
        let missing = listed.filter { state.transactions[$0] == nil }
        for (txid, transaction) in try await Self.inParallel(Array(missing), { ($0, try await client.transaction($0)) }) {
            state.transactions[txid] = transaction
        }

        // Dates are nice to have: carry on without one that can't be fetched.
        let heights = Set(entries.map(\.height).filter { $0 > 0 })
        let undated = heights.filter { state.blockTimes[$0] == nil }
        for (height, time) in try await Self.inParallel(Array(undated), { ($0, try? await client.blockTime(height: $0)) }) {
            state.blockTimes[height] = time
        }

        state.histories = histories
        state.tipHeight = max(tip, heights.max() ?? 0)
        let now = Date()
        state.localBroadcasts = state.localBroadcasts.filter {
            !listed.contains($0.key) && now.timeIntervalSince($0.value) < Self.localBroadcastLife
        }
        state.transactions = state.transactions.filter {
            listed.contains($0.key) || state.localBroadcasts[$0.key] != nil
        }
        state.blockTimes = state.blockTimes.filter { heights.contains($0.key) }
        return try snapshot()
    }

    /// Hands a signed payment to the network.
    public func broadcast(_ transaction: Transaction, with client: ElectrumClient) async throws -> WalletSnapshot {
        try await client.broadcast(transaction)
        state.transactions[transaction.txid] = transaction
        state.localBroadcasts[transaction.txid] = Date()
        return try snapshot()
    }

    private static func inParallel<T: Sendable, R: Sendable>(
        _ items: [T], _ work: @escaping @Sendable (T) async throws -> R
    ) async throws -> [R] {
        try await withThrowingTaskGroup(of: R.self) { group in
            var results: [R] = []
            var rest = items.makeIterator()
            for item in rest.prefixing(parallelRequests) { group.addTask { try await work(item) } }
            while let result = try await group.next() {
                results.append(result)
                if let item = rest.next() { group.addTask { try await work(item) } }
            }
            return results
        }
    }
}

private extension IteratorProtocol {
    mutating func prefixing(_ count: Int) -> [Element] {
        var out: [Element] = []
        while out.count < count, let item = next() { out.append(item) }
        return out
    }
}
