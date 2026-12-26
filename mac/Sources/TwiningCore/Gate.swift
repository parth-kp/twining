import Foundation

public struct Peer: Codable, Equatable, Sendable {
    public var fingerprint: String
    /// What it calls itself. `label` and `picture` are what it's called here.
    public var name: String
    public var icon: String?
    public var v: Int?
    public var label: String?
    public var picture: String?
    /// Only for version 1 phones, which don't say so themselves when they reconnect.
    public var paused: Bool?
    /// Set when we connect to it, rather than it to us.
    public var hosts: [String]?
    public var port: UInt16?

    var dials: Bool { hosts != nil }
}

/// Decides who may connect. Called from network queues, so every access is locked.
public final class Gate: @unchecked Sendable {
    public enum Verdict: Equatable { case known, paired, denied }
    public static let lifetime: TimeInterval = 120

    private let lock = NSLock()
    private var pinned: Set<String>
    private var secret: Data?
    private var expires = Date.distantPast

    public init(pinned: Set<String>) { self.pinned = pinned }

    public func openPairing(now: Date = Date()) -> String {
        var bytes = Data(count: 16)
        let status = bytes.withUnsafeMutableBytes { SecRandomCopyBytes(kSecRandomDefault, 16, $0.baseAddress!) }
        precondition(status == errSecSuccess)
        return lock.withLock {
            secret = bytes
            expires = now.addingTimeInterval(Self.lifetime)
            return bytes.base64URL
        }
    }

    public func closePairing() { lock.withLock { secret = nil } }

    public func pin(_ fingerprint: String) { lock.withLock { _ = pinned.insert(fingerprint) } }

    public func forget(_ fingerprint: String) { lock.withLock { _ = pinned.remove(fingerprint) } }

    var isOpen: Bool { lock.withLock { secret != nil && Date() < expires } }

    /// During the TLS handshake, before the peer has shown a secret.
    public func mayHandshake(_ fingerprint: String, now: Date = Date()) -> Bool {
        lock.withLock { pinned.contains(fingerprint) || (secret != nil && now < expires) }
    }

    public func admit(_ fingerprint: String, secret offered: String?, now: Date = Date()) -> Verdict {
        lock.withLock {
            guard let secret, now < expires, let offered, constantTimeEqual(secret.base64URL, offered) else { return pinned.contains(fingerprint) ? .known : .denied }
            self.secret = nil
            pinned.insert(fingerprint)
            return .paired
        }
    }

    private func constantTimeEqual(_ a: String, _ b: String) -> Bool {
        let x = Array(a.utf8), y = Array(b.utf8)
        guard x.count == y.count else { return false }
        return zip(x, y).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0
    }
}

public enum PairLink {
    public static func make(hosts: [String], port: UInt16, fingerprint: String, secret: String, name: String) -> String {
        var c = URLComponents()
        c.scheme = "twining"
        c.host = "pair"
        c.queryItems = [
            .init(name: "v", value: "1"), .init(name: "h", value: hosts.joined(separator: ",")),
            .init(name: "p", value: String(port)), .init(name: "f", value: fingerprint),
            .init(name: "s", value: secret), .init(name: "n", value: name),
        ]
        return c.string!.replacingOccurrences(of: "+", with: "%2B")
    }
}

extension Data {
    var base64URL: String {
        base64EncodedString().replacingOccurrences(of: "+", with: "-").replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
    }
}
