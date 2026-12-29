#if canImport(Network)
import Foundation
import Network

/// A TLS connection. The system checks the server's certificate and its name; there is no way to
/// skip that check.
public final class NetworkTransport: ElectrumTransport, @unchecked Sendable {
    private let connection: NWConnection
    private let queue = DispatchQueue(label: "nyc.electrum")

    public init?(host: String, port: Int) {
        guard !host.isEmpty, (1...65535).contains(port), let port = NWEndpoint.Port(rawValue: UInt16(port)) else {
            return nil
        }
        let tls = NWProtocolTLS.Options()
        sec_protocol_options_set_min_tls_protocol_version(tls.securityProtocolOptions, .TLSv12)
        let tcp = NWProtocolTCP.Options()
        tcp.connectionTimeout = 15
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 60
        connection = NWConnection(host: NWEndpoint.Host(host), port: port, using: NWParameters(tls: tls, tcp: tcp))
    }

    public func open() async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            // Only touched on `queue`.
            var answered = false
            func answer(_ result: Result<Void, Error>) {
                guard !answered else { return }
                answered = true
                continuation.resume(with: result)
            }
            connection.stateUpdateHandler = { [connection] state in
                switch state {
                case .ready: answer(.success(()))
                case .waiting(let error), .failed(let error):
                    answer(.failure(ElectrumError.connectionFailed(error.localizedDescription)))
                    connection.cancel()
                case .cancelled: answer(.failure(ElectrumError.notConnected))
                default: break
                }
            }
            connection.start(queue: queue)
            queue.asyncAfter(deadline: .now() + 20) { [connection] in
                if !answered { connection.cancel() }
                answer(.failure(ElectrumError.timedOut))
            }
        }
    }

    public func send(_ data: Data) async throws {
        try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, Error>) in
            connection.send(content: data, completion: .contentProcessed { error in
                if let error { continuation.resume(throwing: error) } else { continuation.resume() }
            })
        }
    }

    public func receive() async throws -> Data {
        try await withCheckedThrowingContinuation { continuation in
            connection.receive(minimumIncompleteLength: 1, maximumLength: 1 << 16) { data, _, _, error in
                if let data, !data.isEmpty {
                    continuation.resume(returning: data)
                } else {
                    continuation.resume(throwing: error ?? ElectrumError.notConnected as Error)
                }
            }
        }
    }

    public func close() { connection.cancel() }
}
#endif
