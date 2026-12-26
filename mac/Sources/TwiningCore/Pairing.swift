import CryptoKit
import Foundation

public enum Pairing: Equatable {
    case idle, connecting, waiting(name: String), failed(String)
    /// Both computers show these digits, and a person checks they are the same.
    case compare(digits: String, name: String)
}

/// One try at pairing two computers.
@MainActor
final class Attempt {
    let conn: FrameConn, listening: Bool
    var fingerprint = "", name = "", icon: String?
    var agreed = false, matched = false

    init(_ c: FrameConn, listening: Bool) { conn = c; self.listening = listening }

    static func nonce() -> Data { Data((0..<32).map { _ in UInt8.random(in: .min ... .max) }) }

    nonisolated static func digits(listener: String, dialer: String, a: Data, b: Data) -> String {
        var h = SHA256()
        h.update(data: Data("twining-pair".utf8))
        for d in [Data(hex: listener) ?? Data(), Data(hex: dialer) ?? Data(), a, b] { h.update(data: d) }
        let n = h.finalize().prefix(8).reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        return String(format: "%06llu", n % 1_000_000)
    }
}

extension Data {
    init?(hex: String) {
        let c = Array(hex.utf8)
        guard c.count % 2 == 0 else { return nil }
        self.init()
        for i in stride(from: 0, to: c.count, by: 2) {
            guard let b = UInt8(String(decoding: c[i...i + 1], as: UTF8.self), radix: 16) else { return nil }
            append(b)
        }
    }

    var hex: String { map { String(format: "%02x", $0) }.joined() }
}
