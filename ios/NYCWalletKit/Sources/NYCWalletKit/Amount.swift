import Foundation

/// An amount in the smallest unit, one hundred-millionth of a NYC.
public struct Amount: Codable, Hashable, Comparable, Sendable {
    public static let unitsPerCoin: Int64 = 100_000_000
    public static let zero = Amount(0)

    public let units: Int64

    public init(_ units: Int64) { self.units = units }

    public static func < (a: Amount, b: Amount) -> Bool { a.units < b.units }

    /// Sums stop at the largest value instead of crashing: a dishonest server can send any number.
    public static func + (a: Amount, b: Amount) -> Amount {
        let (sum, overflow) = a.units.addingReportingOverflow(b.units)
        return Amount(overflow ? (b.units > 0 ? .max : .min) : sum)
    }

    public static func - (a: Amount, b: Amount) -> Amount {
        let (difference, overflow) = a.units.subtractingReportingOverflow(b.units)
        return Amount(overflow ? (b.units > 0 ? .min : .max) : difference)
    }

    /// Reads what a person typed, such as "1250.5". `decimalSeparator` is the only separator allowed
    /// in it, so "1,250" is never read as 1.25 or the other way round.
    public init?(text: String, decimalSeparator: String = ".") {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let parts = text.components(separatedBy: decimalSeparator)
        guard !decimalSeparator.isEmpty, parts.count <= 2, let whole = parts.first else { return nil }
        let fraction = parts.count == 2 ? parts[1] : ""
        guard !(whole.isEmpty && fraction.isEmpty), fraction.utf8.count <= 8,
              (whole + fraction).utf8.allSatisfy({ (48...57).contains($0) }) else { return nil }
        let padded = fraction + String(repeating: "0", count: 8 - fraction.utf8.count)
        guard let coins = Int64(whole.isEmpty ? "0" : whole), let rest = Int64(padded) else { return nil }
        let (scaled, overflow) = coins.multipliedReportingOverflow(by: Self.unitsPerCoin)
        let (total, overflow2) = scaled.addingReportingOverflow(rest)
        guard !overflow, !overflow2 else { return nil }
        units = total
    }

    /// Plain digits with a chosen decimal separator and no grouping, as `init(text:)` reads them.
    public func plain(decimalSeparator: String = ".") -> String { format(grouping: "", decimal: decimalSeparator) }

    public func format(grouping: String, decimal: String) -> String {
        let magnitude = units.magnitude
        let scale = UInt64(Self.unitsPerCoin)
        let digits = Array(String(magnitude / scale))
        var whole = ""
        for (i, digit) in digits.enumerated() {
            if i > 0, (digits.count - i) % 3 == 0 { whole += grouping }
            whole.append(digit)
        }
        var fraction = String(magnitude % scale)
        fraction = String(repeating: "0", count: 8 - fraction.count) + fraction
        while fraction.hasSuffix("0") { fraction.removeLast() }
        return (units < 0 ? "-" : "") + whole + (fraction.isEmpty ? "" : decimal + fraction)
    }
}

/// A payment request such as `newyorkcoin:R...?amount=25&label=Coffee`.
public struct PaymentRequest: Equatable, Sendable {
    public let address: Address
    public var amount: Amount?
    public var label: String?

    public init(address: Address, amount: Amount? = nil, label: String? = nil) {
        self.address = address
        self.amount = amount
        self.label = label
    }

    /// Reads a scanned code or a link: a bare address or a NewYorkCoin URI.
    public init(_ text: String) throws {
        let text = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let prefix = NewYorkCoin.uriScheme + ":"
        guard text.lowercased().hasPrefix(prefix) else {
            if text.contains(":") { throw AddressError.otherCoin }
            self.init(address: try Address(text))
            return
        }
        var body = text.dropFirst(prefix.count)
        while body.hasPrefix("/") { body = body.dropFirst() }
        let parts = body.split(separator: "?", maxSplits: 1, omittingEmptySubsequences: false)
        self.init(address: try Address(String(parts[0])))
        guard parts.count == 2 else { return }
        for pair in parts[1].split(separator: "&") {
            let field = pair.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false).map(String.init)
            guard field.count == 2 else { continue }
            let value = field[1].removingPercentEncoding ?? field[1]
            switch field[0].lowercased() {
            case "amount":
                guard let amount = Amount(text: value) else { throw AddressError.notAnAddress }
                self.amount = amount
            case "label": label = value
            // BIP21: a wallet that doesn't understand a required field must not pay.
            case let name where name.hasPrefix("req-"): throw AddressError.notAnAddress
            default: break
            }
        }
    }

    public var uri: String {
        var query: [String] = []
        if let amount, amount > .zero { query.append("amount=" + amount.plain()) }
        if let label, !label.isEmpty,
           let encoded = label.addingPercentEncoding(withAllowedCharacters: .alphanumerics) {
            query.append("label=" + encoded)
        }
        return NewYorkCoin.uriScheme + ":" + address.string + (query.isEmpty ? "" : "?" + query.joined(separator: "&"))
    }
}
