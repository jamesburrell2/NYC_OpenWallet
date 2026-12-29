import Foundation

/// Everything the wallet has learned from the server. It holds no keys, and it can always be
/// rebuilt by syncing again.
public struct WalletState: Codable, Sendable {
    struct Entry: Codable, Equatable, Sendable {
        let txid: String
        /// 0 or less while the transaction waits for a block.
        let height: Int
    }

    struct AddressHistory: Codable, Equatable, Sendable {
        var status: String
        var entries: [Entry]
    }

    var histories: [KeyPath: AddressHistory] = [:]
    var transactions: [String: Transaction] = [:]
    var blockTimes: [Int: UInt32] = [:]
    /// Payments sent from here that the server hasn't listed yet.
    var localBroadcasts: [String: Date] = [:]
    public internal(set) var tipHeight = 0

    public init() {}
}

public struct Activity: Identifiable, Equatable, Sendable {
    public enum Kind: Sendable { case received, sent, movedToSelf, mined }

    public var id: String { txid }
    public let txid: String
    public let kind: Kind
    /// What it did to the balance: negative for a payment sent.
    public let change: Amount
    /// Who was paid, for a payment sent.
    public let recipients: [String]
    public let date: Date?
    public let confirmations: Int
}

public struct WalletSnapshot: Equatable, Sendable {
    /// What can be sent now.
    public var available = Amount.zero
    /// Incoming payments that aren't in a block yet.
    public var pending = Amount.zero
    /// Mining rewards that can't be spent yet.
    public var maturing = Amount.zero
    public var coins: [Coin] = []
    public var activity: [Activity] = []
    public var receiveAddress: Address
    public var changeAddress: Address
    public var tipHeight = 0

    public var total: Amount { available + pending + maturing }
}

/// Derives the account's addresses and remembers them.
struct AddressBook {
    let account: HDPublicKey
    private var chains: [UInt32: HDPublicKey] = [:]
    private var addresses: [KeyPath: Address] = [:]

    init(account: HDPublicKey) { self.account = account }

    mutating func address(at path: KeyPath) throws -> Address {
        if let known = addresses[path] { return known }
        let chain = try chains[path.chain] ?? account.child(path.chain)
        chains[path.chain] = chain
        let address = Address(publicKey: try chain.child(path.index).key)
        addresses[path] = address
        return address
    }
}

extension WalletState {
    /// Works out balances and activity from the transactions themselves.
    func snapshot(addresses: inout AddressBook) throws -> WalletSnapshot {
        var heights: [String: Int] = [:]
        for entry in histories.values.flatMap(\.entries) {
            heights[entry.txid] = max(heights[entry.txid] ?? 0, entry.height)
        }
        for txid in localBroadcasts.keys where heights[txid] == nil { heights[txid] = 0 }

        var used: [UInt32: UInt32] = [:]
        for (path, history) in histories where !history.entries.isEmpty {
            used[path.chain] = max(used[path.chain] ?? 0, path.index + 1)
        }
        var mine: [Data: KeyPath] = [:]
        for path in histories.keys { mine[try addresses.address(at: path).script] = path }

        let known = heights.keys.compactMap { txid in transactions[txid].map { (txid, $0) } }
        var owned: [Outpoint: (Amount, KeyPath)] = [:]
        var spent: Set<Outpoint> = []
        for (txid, transaction) in known {
            for (i, output) in transaction.outputs.enumerated() {
                if let path = mine[output.script] { owned[Outpoint(txid, UInt32(i))] = (output.amount, path) }
            }
            for input in transaction.inputs { spent.insert(Outpoint(input.previousTxid, input.previousIndex)) }
        }
        // Change of a payment that the server hasn't listed yet uses up its address too.
        for txid in localBroadcasts.keys {
            for output in transactions[txid]?.outputs ?? [] {
                if let path = mine[output.script] {
                    used[path.chain] = max(used[path.chain] ?? 0, path.index + 1)
                }
            }
        }

        var snapshot = WalletSnapshot(
            receiveAddress: try addresses.address(at: KeyPath(chain: 0, index: used[0] ?? 0)),
            changeAddress: try addresses.address(at: KeyPath(chain: 1, index: used[1] ?? 0))
        )
        snapshot.tipHeight = tipHeight

        for (txid, transaction) in known {
            let height = heights[txid] ?? 0
            let confirmations = height > 0 ? max(tipHeight - height + 1, 1) : 0
            let ownInputs = transaction.inputs.compactMap {
                owned[Outpoint($0.previousTxid, $0.previousIndex)]?.0
            }
            let isOwn = !ownInputs.isEmpty && ownInputs.count == transaction.inputs.count

            var received = Amount.zero
            for i in transaction.outputs.indices {
                let outpoint = Outpoint(txid, UInt32(i))
                guard let (amount, path) = owned[outpoint] else { continue }
                received = received + amount
                if spent.contains(outpoint) { continue }
                if transaction.isCoinbase && confirmations < NewYorkCoin.coinbaseDepth {
                    snapshot.maturing = snapshot.maturing + amount
                } else if confirmations == 0 && !isOwn {
                    snapshot.pending = snapshot.pending + amount
                } else {
                    snapshot.available = snapshot.available + amount
                    snapshot.coins.append(Coin(txid: txid, index: UInt32(i), amount: amount, path: path,
                                               address: try addresses.address(at: path)))
                }
            }

            let change = received - ownInputs.reduce(.zero, +)
            let recipients = transaction.outputs.filter { mine[$0.script] == nil }
                .compactMap { Address(script: $0.script)?.string }
            let kind: Activity.Kind
            if transaction.isCoinbase {
                kind = .mined
            } else if ownInputs.isEmpty {
                kind = .received
            } else if isOwn && transaction.outputs.allSatisfy({ mine[$0.script] != nil }) {
                kind = .movedToSelf
            } else {
                kind = change > .zero ? .received : .sent
            }
            snapshot.activity.append(Activity(
                txid: txid, kind: kind, change: change,
                recipients: kind == .sent ? recipients : [],
                date: blockTimes[height].map { Date(timeIntervalSince1970: TimeInterval($0)) }
                    ?? localBroadcasts[txid],
                confirmations: confirmations
            ))
        }
        snapshot.activity.sort { ($0.confirmations, $0.txid) < ($1.confirmations, $1.txid) }
        return snapshot
    }
}

private struct Outpoint: Hashable {
    let txid: String
    let index: UInt32
    init(_ txid: String, _ index: UInt32) {
        self.txid = txid
        self.index = index
    }
}
