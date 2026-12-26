import Foundation
import Network

public final class FrameConn: @unchecked Sendable {
    let conn: NWConnection
    private let queue = DispatchQueue(label: "twining.conn")

    init(_ conn: NWConnection) { self.conn = conn }

    func start(within seconds: Double = 10) async throws {
        let once = Once()
        try await withCheckedThrowingContinuation { (k: CheckedContinuation<Void, Error>) in
            conn.stateUpdateHandler = { [conn] state in
                switch state {
                case .ready: once.run { k.resume() }
                // Refused or unreachable. Network.framework would keep trying; the caller has its own plan.
                case .waiting(let e): once.run { k.resume(throwing: e) }; conn.cancel()
                case .failed(let e): once.run { k.resume(throwing: e) }; conn.cancel()
                case .cancelled: once.run { k.resume(throwing: WireError.closed) }
                default: break
                }
            }
            conn.start(queue: queue)
            queue.asyncAfter(deadline: .now() + seconds) { [conn] in once.run { conn.cancel(); k.resume(throwing: WireError.timeout) } }
        }
    }

    var peerFingerprint: String? {
        guard let tls = conn.metadata(definition: NWProtocolTLS.definition) as? NWProtocolTLS.Metadata else { return nil }
        var leaf: Data?
        sec_protocol_metadata_access_peer_certificate_chain(tls.securityProtocolMetadata) { c in
            if leaf == nil { leaf = SecCertificateCopyData(sec_certificate_copy_ref(c).takeRetainedValue()) as Data }
        }
        return leaf.map(sha256Hex)
    }

    public func send(_ header: Header, body: Data = Data()) async throws {
        let data = try FrameCodec.encode(header, body: body)
        try await withCheckedThrowingContinuation { (k: CheckedContinuation<Void, Error>) in
            conn.send(content: data, completion: .contentProcessed { e in
                if let e { k.resume(throwing: e) } else { k.resume() }
            })
        }
    }

    public func next() async throws -> Frame {
        let n = try FrameCodec.headerLength(try await read(4))
        let h = try FrameCodec.header(try await read(n))
        let at = Clock.now
        return Frame(header: h, body: (h.size ?? 0) > 0 ? try await read(h.size!) : Data(), at: at)
    }

    var remote: (host: String, port: UInt16)? {
        guard case .hostPort(let h, let p) = conn.currentPath?.remoteEndpoint, case .ipv4(let a) = h else { return nil }
        return (a.rawValue.map(String.init).joined(separator: "."), p.rawValue)
    }

    public func close() { conn.cancel() }

    private func read(_ n: Int) async throws -> Data {
        try await withCheckedThrowingContinuation { k in
            conn.receive(minimumIncompleteLength: n, maximumLength: n) { d, _, _, e in
                if let d, d.count == n { k.resume(returning: d) } else { k.resume(throwing: e ?? WireError.closed) }
            }
        }
    }
}

final class Once: @unchecked Sendable {
    private let lock = NSLock()
    private var done = false
    func run(_ f: () -> Void) {
        let go = lock.withLock { () -> Bool in defer { done = true }; return !done }
        if go { f() }
    }
}
