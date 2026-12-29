import Foundation

/// An output the wallet owns and can spend.
public struct Coin: Equatable, Sendable {
    public let txid: String
    public let index: UInt32
    public let amount: Amount
    let path: KeyPath
    let address: Address
}

public enum PaymentError: Error, Equatable {
    case zeroAmount
    case insufficientFunds(available: Amount)
    /// The amount is spread over too many small coins for one transaction.
    case tooManyCoins(largestPayment: Amount)
    case wrongKeys
}

/// A payment that is ready for review: which coins it spends and where they go.
///
/// NewYorkCoin has no fees, so everything the inputs hold goes to the recipient or comes back as
/// change. The input amounts are read from transactions whose ids the wallet has recomputed, so a
/// dishonest server can't make the wallet give money away as a hidden fee.
public struct Payment: Sendable {
    /// Keeps a transaction near 15 kB. Old nodes are pickier about big transactions with no fee.
    public static let maxInputs = 100

    public let recipient: Address
    public let amount: Amount
    public let change: Amount
    let coins: [Coin]
    let transaction: Transaction

    /// The largest payment possible in one transaction with these coins.
    public static func largest(from coins: [Coin]) -> Amount {
        sorted(coins).prefix(maxInputs).reduce(.zero) { $0 + $1.amount }
    }

    private static func sorted(_ coins: [Coin]) -> [Coin] {
        coins.sorted { ($1.amount, $0.txid, $0.index) < ($0.amount, $1.txid, $1.index) }
    }

    public init(to recipient: Address, amount: Amount, from coins: [Coin], changeTo changeAddress: Address) throws {
        guard amount > .zero else { throw PaymentError.zeroAmount }
        let available = coins.reduce(Amount.zero) { $0 + $1.amount }
        guard amount <= available else { throw PaymentError.insufficientFunds(available: available) }
        let largest = Self.largest(from: coins)
        guard amount <= largest else { throw PaymentError.tooManyCoins(largestPayment: largest) }

        var chosen: [Coin] = []
        var total = Amount.zero
        for coin in Self.sorted(coins) where total < amount {
            chosen.append(coin)
            total = total + coin.amount
        }

        var outputs = [Transaction.Output(amount: amount, script: recipient.script)]
        let change = total - amount
        if change > .zero {
            // A random position, so that the order doesn't reveal which output is the change.
            outputs.insert(.init(amount: change, script: changeAddress.script), at: Int.random(in: 0...1))
        }
        transaction = Transaction(
            version: 1,
            inputs: try chosen.map { coin in
                guard let hash = Data(hex: coin.txid), hash.count == 32 else { throw TransactionError.malformed }
                return .init(previousHash: Data(hash.reversed()), previousIndex: coin.index,
                             script: Data(), sequence: .max)
            },
            outputs: outputs,
            lockTime: 0
        )
        self.recipient = recipient
        self.amount = amount
        self.change = change
        self.coins = chosen
    }

    public func signed(with keys: AccountKeys) throws -> Transaction {
        var signed = transaction
        for (i, coin) in coins.enumerated() {
            let privateKey = try keys.privateKey(at: coin.path)
            let publicKey = try Secp256k1.publicKey(for: privateKey)
            guard Address(publicKey: publicKey) == coin.address else { throw PaymentError.wrongKeys }
            let hash = transaction.signatureHash(input: i, spending: coin.address.script)
            let signature = try Secp256k1.sign(hash: hash, privateKey: privateKey) + Data([1])
            signed.inputs[i].script = Data([UInt8(signature.count)]) + signature
                + Data([UInt8(publicKey.count)]) + publicKey
        }
        return signed
    }
}
