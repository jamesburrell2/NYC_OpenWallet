import Foundation

public enum TransactionError: Error { case malformed }

/// A transaction. Witness data is read past and dropped: the wallet only makes legacy
/// transactions, and the transaction id never covers the witness.
public struct Transaction: Equatable, Sendable {
    struct Input: Equatable, Sendable {
        /// In the byte order used inside transactions, the reverse of how ids are shown.
        var previousHash: Data
        var previousIndex: UInt32
        var script: Data
        var sequence: UInt32

        var previousTxid: String { Data(previousHash.reversed()).hex }
        var isCoinbase: Bool { previousIndex == .max && previousHash.allSatisfy { $0 == 0 } }
    }

    struct Output: Equatable, Sendable {
        var amount: Amount
        var script: Data
    }

    var version: UInt32
    var inputs: [Input]
    var outputs: [Output]
    var lockTime: UInt32

    var isCoinbase: Bool { inputs.count == 1 && inputs[0].isCoinbase }

    public var txid: String { Data(Hash.sha256d(serialized).reversed()).hex }

    public var serialized: Data {
        var out = Data()
        out.append(littleEndian: version)
        out.append(varInt: inputs.count)
        for input in inputs {
            out.append(input.previousHash)
            out.append(littleEndian: input.previousIndex)
            out.append(varInt: input.script.count)
            out.append(input.script)
            out.append(littleEndian: input.sequence)
        }
        out.append(varInt: outputs.count)
        for output in outputs {
            out.append(littleEndian: UInt64(bitPattern: output.amount.units))
            out.append(varInt: output.script.count)
            out.append(output.script)
        }
        out.append(littleEndian: lockTime)
        return out
    }

    init(version: UInt32, inputs: [Input], outputs: [Output], lockTime: UInt32) {
        self.version = version
        self.inputs = inputs
        self.outputs = outputs
        self.lockTime = lockTime
    }

    public init(_ data: Data) throws {
        var reader = ByteReader(data)
        version = try reader.integer()
        var count = try reader.varInt()
        var hasWitness = false
        if count == 0 {
            guard try reader.byte() == 1 else { throw TransactionError.malformed }
            hasWitness = true
            count = try reader.varInt()
        }
        inputs = []
        for _ in 0..<count {
            inputs.append(Input(previousHash: try reader.bytes(32), previousIndex: try reader.integer(),
                                script: try reader.varBytes(), sequence: try reader.integer()))
        }
        outputs = []
        for _ in 0..<(try reader.varInt()) {
            let units: UInt64 = try reader.integer()
            guard let amount = Int64(exactly: units) else { throw TransactionError.malformed }
            outputs.append(Output(amount: Amount(amount), script: try reader.varBytes()))
        }
        if hasWitness {
            for _ in inputs { for _ in 0..<(try reader.varInt()) { _ = try reader.varBytes() } }
        }
        lockTime = try reader.integer()
        guard reader.isAtEnd, !inputs.isEmpty else { throw TransactionError.malformed }
    }

    /// The hash that input `index` signs with SIGHASH_ALL.
    func signatureHash(input index: Int, spending script: Data) -> Data {
        var copy = self
        for i in copy.inputs.indices { copy.inputs[i].script = i == index ? script : Data() }
        var preimage = copy.serialized
        preimage.append(littleEndian: UInt32(1))
        return Hash.sha256d(preimage)
    }
}

extension Transaction: Codable {
    public init(from decoder: Decoder) throws {
        try self.init(try decoder.singleValueContainer().decode(Data.self))
    }

    public func encode(to encoder: Encoder) throws {
        var container = encoder.singleValueContainer()
        try container.encode(serialized)
    }
}

private struct ByteReader {
    private let data: [UInt8]
    private var position = 0

    init(_ data: Data) { self.data = [UInt8](data) }

    var isAtEnd: Bool { position == data.count }

    mutating func bytes(_ count: Int) throws -> Data {
        guard count >= 0, count <= data.count - position else { throw TransactionError.malformed }
        defer { position += count }
        return Data(data[position..<position + count])
    }

    mutating func byte() throws -> UInt8 { try bytes(1)[0] }

    mutating func integer<T: FixedWidthInteger>() throws -> T {
        try bytes(T.bitWidth / 8).reversed().reduce(T(0)) { $0 << 8 | T($1) }
    }

    /// A length or count. Anything longer than the data itself is refused before it is used.
    mutating func varInt() throws -> Int {
        let first = try byte()
        let value: UInt64
        switch first {
        case 0xfd: value = UInt64(try integer() as UInt16)
        case 0xfe: value = UInt64(try integer() as UInt32)
        case 0xff: value = try integer()
        default: value = UInt64(first)
        }
        guard value <= UInt64(data.count) else { throw TransactionError.malformed }
        return Int(value)
    }

    mutating func varBytes() throws -> Data { try bytes(try varInt()) }
}

private extension Data {
    mutating func append<T: FixedWidthInteger>(littleEndian value: T) {
        for i in 0..<(T.bitWidth / 8) { append(UInt8(truncatingIfNeeded: value >> T(8 * i))) }
    }

    mutating func append(varInt value: Int) {
        switch value {
        case ..<0xfd: append(UInt8(value))
        case ...0xffff: append(0xfd); append(littleEndian: UInt16(value))
        default: append(0xfe); append(littleEndian: UInt32(value))
        }
    }
}
