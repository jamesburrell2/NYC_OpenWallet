import Foundation

public enum ElectrumError: Error, Equatable {
    case notConnected
    case timedOut
    case connectionFailed(String)
    /// The server answered with an error, such as a refused transaction.
    case server(String)
    case unexpectedAnswer
    /// The server follows a different coin or network.
    case wrongNetwork
}

/// A byte stream to a server.
public protocol ElectrumTransport: Sendable {
    func open() async throws
    func send(_ data: Data) async throws
    /// The next bytes. Throws when the connection has ended.
    func receive() async throws -> Data
    func close()
}

enum JSONValue: Codable, Equatable, Sendable {
    case null, bool(Bool), int(Int), double(Double), string(String), array([JSONValue]), object([String: JSONValue])

    init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let v = try? c.decode(Bool.self) { self = .bool(v) }
        else if let v = try? c.decode(Int.self) { self = .int(v) }
        else if let v = try? c.decode(Double.self) { self = .double(v) }
        else if let v = try? c.decode(String.self) { self = .string(v) }
        else if let v = try? c.decode([JSONValue].self) { self = .array(v) }
        else { self = .object(try c.decode([String: JSONValue].self)) }
    }

    func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .null: try c.encodeNil()
        case .bool(let v): try c.encode(v)
        case .int(let v): try c.encode(v)
        case .double(let v): try c.encode(v)
        case .string(let v): try c.encode(v)
        case .array(let v): try c.encode(v)
        case .object(let v): try c.encode(v)
        }
    }

    var string: String? { if case .string(let v) = self { return v } else { return nil } }
    var int: Int? { if case .int(let v) = self { return v } else { return nil } }
    var array: [JSONValue]? { if case .array(let v) = self { return v } else { return nil } }
    subscript(key: String) -> JSONValue? { if case .object(let v) = self { return v[key] } else { return nil } }
}

/// Speaks the Electrum protocol, one JSON object per line.
public actor ElectrumClient {
    public enum Event: Equatable, Sendable {
        case newBlock(height: Int)
        case addressChanged
        case disconnected
    }

    public static let mainGenesisHash = "5597f25c062a3038c7fd815fe46c67dedfcb3c839fbc8e01ed4044540d08fe48"
    private static let maxLineLength = 32 << 20

    /// What the server announces by itself, for one listener.
    public nonisolated let events: AsyncStream<Event>
    private let eventSink: AsyncStream<Event>.Continuation
    private let transport: ElectrumTransport
    private let timeout: TimeInterval
    private let genesisHash: String
    private var nextID = 0
    private var waiting: [Int: CheckedContinuation<JSONValue, Error>] = [:]
    private var isOpen = false
    private var reader: Task<Void, Never>?

    public init(transport: ElectrumTransport, genesisHash: String = ElectrumClient.mainGenesisHash,
                timeout: TimeInterval = 30) {
        self.transport = transport
        self.timeout = timeout
        self.genesisHash = genesisHash
        (events, eventSink) = AsyncStream.makeStream(of: Event.self)
    }

    /// Connects, and checks that the server follows the NewYorkCoin network.
    public func connect() async throws {
        try await transport.open()
        isOpen = true
        reader = Task { [weak self, transport] in
            var buffer = Data()
            do {
                while !Task.isCancelled {
                    buffer.append(try await transport.receive())
                    while let end = buffer.firstIndex(of: 10) {
                        await self?.handle(line: Data(buffer[buffer.startIndex..<end]))
                        buffer = Data(buffer[(end + 1)...])
                    }
                    if buffer.count > Self.maxLineLength { throw ElectrumError.unexpectedAnswer }
                }
            } catch {}
            await self?.disconnect()
        }
        do {
            _ = try await request("server.version", [.string("NYC Wallet iOS"), .string("1.4")])
            guard try await request("server.features", [])["genesis_hash"]?.string == genesisHash else {
                throw ElectrumError.wrongNetwork
            }
        } catch {
            disconnect()
            throw error
        }
    }

    public func disconnect() {
        guard isOpen else { return }
        isOpen = false
        reader?.cancel()
        transport.close()
        let abandoned = waiting.values
        waiting = [:]
        for continuation in abandoned { continuation.resume(throwing: ElectrumError.notConnected) }
        eventSink.yield(.disconnected)
        eventSink.finish()
    }

    func request(_ method: String, _ params: [JSONValue]) async throws -> JSONValue {
        guard isOpen else { throw ElectrumError.notConnected }
        nextID += 1
        let id = nextID
        let message = try JSONEncoder().encode(JSONValue.object([
            "jsonrpc": .string("2.0"), "id": .int(id), "method": .string(method), "params": .array(params),
        ])) + Data([10])
        let clock = Task { [weak self, timeout] in
            try await Task.sleep(nanoseconds: UInt64(timeout * 1_000_000_000))
            await self?.finish(id, .failure(ElectrumError.timedOut))
        }
        defer { clock.cancel() }
        return try await withCheckedThrowingContinuation { continuation in
            waiting[id] = continuation
            Task { [transport] in
                do { try await transport.send(message) } catch { finish(id, .failure(error)) }
            }
        }
    }

    private func finish(_ id: Int, _ result: Result<JSONValue, Error>) {
        waiting.removeValue(forKey: id)?.resume(with: result)
    }

    private func handle(line: Data) {
        guard let message = try? JSONDecoder().decode(JSONValue.self, from: line) else { return }
        if let id = message["id"]?.int {
            if let error = message["error"], error != .null {
                finish(id, .failure(ElectrumError.server(error["message"]?.string ?? error.string ?? "Unknown error")))
            } else {
                finish(id, .success(message["result"] ?? .null))
            }
            return
        }
        switch message["method"]?.string {
        case "blockchain.headers.subscribe":
            if let height = message["params"]?.array?.first?["height"]?.int {
                eventSink.yield(.newBlock(height: height))
            }
        case "blockchain.scripthash.subscribe": eventSink.yield(.addressChanged)
        default: break
        }
    }
}

extension ElectrumClient {
    func tipHeight() async throws -> Int {
        guard let height = try await request("blockchain.headers.subscribe", [])["height"]?.int else {
            throw ElectrumError.unexpectedAnswer
        }
        return height
    }

    /// The address's status: a hash that changes with its history, or nil if it was never used.
    func subscribe(_ address: Address) async throws -> String? {
        let answer = try await request("blockchain.scripthash.subscribe", [.string(address.scriptHash)])
        if answer == .null { return nil }
        guard let status = answer.string else { throw ElectrumError.unexpectedAnswer }
        return status
    }

    func history(_ address: Address) async throws -> [WalletState.Entry] {
        guard let list = try await request("blockchain.scripthash.get_history",
                                           [.string(address.scriptHash)]).array else {
            throw ElectrumError.unexpectedAnswer
        }
        return try list.map {
            guard let txid = $0["tx_hash"]?.string, let height = $0["height"]?.int else {
                throw ElectrumError.unexpectedAnswer
            }
            return .init(txid: txid.lowercased(), height: height)
        }
    }

    /// A transaction whose contents have been checked against its id.
    func transaction(_ txid: String) async throws -> Transaction {
        guard let hex = try await request("blockchain.transaction.get", [.string(txid)]).string,
              let data = Data(hex: hex), let transaction = try? Transaction(data), transaction.txid == txid else {
            throw ElectrumError.unexpectedAnswer
        }
        return transaction
    }

    func blockTime(height: Int) async throws -> UInt32 {
        guard let hex = try await request("blockchain.block.header", [.int(height)]).string,
              let header = Data(hex: String(hex.prefix(160))), header.count == 80 else {
            throw ElectrumError.unexpectedAnswer
        }
        return header[68..<72].reversed().reduce(0) { $0 << 8 | UInt32($1) }
    }

    func broadcast(_ transaction: Transaction) async throws {
        let answer = try await request("blockchain.transaction.broadcast", [.string(transaction.serialized.hex)])
        guard answer.string?.lowercased() == transaction.txid else { throw ElectrumError.unexpectedAnswer }
    }
}
