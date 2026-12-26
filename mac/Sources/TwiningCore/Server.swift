import Foundation
import Network

final class Server {
    static let preferredPort: UInt16 = 47811
    private let identity: Identity
    private let gate: Gate
    private var name: String
    private var listener: NWListener?
    var onConnection: (FrameConn) -> Void = { _ in }
    var onPort: (UInt16?) -> Void = { _ in }

    init(identity: Identity, gate: Gate, name: String) {
        self.identity = identity
        self.gate = gate
        self.name = name
    }

    func start(port: UInt16 = Server.preferredPort) {
        stop()
        let gate = gate
        let params = Self.parameters(identity) { gate.mayHandshake($0) }
        params.allowLocalEndpointReuse = true
        guard let l = try? NWListener(using: params, on: NWEndpoint.Port(rawValue: port) ?? .any) else { return onPort(nil) }
        l.service = service
        l.newConnectionHandler = { [weak self] c in self?.onConnection(FrameConn(c)) }
        l.stateUpdateHandler = { [weak self, weak l] state in
            guard let self, let l, l === self.listener else { return }
            switch state {
            case .ready: self.onPort(l.port?.rawValue)
            case .failed: port == 0 ? self.onPort(nil) : self.start(port: 0)
            default: break
            }
        }
        listener = l
        l.start(queue: .main)
    }

    private var service: NWListener.Service {
        .init(name: name, type: Nearby.type, txtRecord: NWTXTRecord(["id": String(identity.fingerprint.prefix(16))]))
    }

    func rename(_ s: String) {
        name = s
        listener?.service = service
    }

    static func parameters(_ identity: Identity, trusts: @escaping @Sendable (String) -> Bool) -> NWParameters {
        let tls = NWProtocolTLS.Options(), sec = tls.securityProtocolOptions
        sec_protocol_options_set_local_identity(sec, sec_identity_create(identity.secIdentity)!)
        sec_protocol_options_set_min_tls_protocol_version(sec, .TLSv13)
        sec_protocol_options_set_peer_authentication_required(sec, true)
        // A resumed session would skip the check below.
        sec_protocol_options_set_tls_resumption_enabled(sec, false)
        sec_protocol_options_set_tls_tickets_enabled(sec, false)
        sec_protocol_options_set_verify_block(sec, { _, trust, done in
            let t = sec_trust_copy_ref(trust).takeRetainedValue()
            guard let leaf = (SecTrustCopyCertificateChain(t) as? [SecCertificate])?.first else { return done(false) }
            done(trusts(sha256Hex(SecCertificateCopyData(leaf) as Data)))
        }, .global(qos: .userInitiated))
        let tcp = NWProtocolTCP.Options()
        tcp.noDelay = true
        tcp.enableKeepalive = true
        tcp.keepaliveIdle = 120
        tcp.keepaliveInterval = 15
        tcp.keepaliveCount = 3
        return NWParameters(tls: tls, tcp: tcp)
    }

    func stop() {
        listener?.cancel()
        listener = nil
    }

    static func localIPv4() -> [String] {
        var head: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&head) == 0 else { return [] }
        defer { freeifaddrs(head) }
        var out: [String] = []
        for p in sequence(first: head, next: { $0?.pointee.ifa_next }) {
            guard let i = p?.pointee, let a = i.ifa_addr, a.pointee.sa_family == UInt8(AF_INET),
                  i.ifa_flags & UInt32(IFF_UP) != 0, i.ifa_flags & UInt32(IFF_LOOPBACK | IFF_POINTOPOINT) == 0 else { continue }
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(a, socklen_t(a.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                out.append(String(cString: host))
            }
        }
        return out
    }
}
