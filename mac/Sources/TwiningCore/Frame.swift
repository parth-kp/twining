import Foundation

public struct Header: Codable, Equatable, Sendable {
    public var t: String
    public var v: Int?
    public var ch: String?
    public var dir: String?
    public var name: String?
    public var secret: String?
    public var id: String?
    public var kind: String?
    public var mime: String?
    public var size: Int?
    public var total: Int64?
    public var offset: Int64?
    public var sha256: String?
    public var ok: Bool?
    public var on: Bool?
    public var icon: String?
    public var age: Int64?
    public var nonce: String?

    public init(_ t: String, id: String? = nil) {
        self.t = t
        self.id = id
    }
}

public struct Frame: Sendable {
    public var header: Header
    public var body: Data
    /// When the header arrived. A large body can take a long time after it.
    var at = Clock.now
}

/// Seconds on a clock that keeps running during sleep and ignores changes to the time of day.
enum Clock {
    static var now: TimeInterval { Double(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)) / 1e9 }
}

public enum WireError: Error { case badFrame, closed, timeout, denied, cancelled, hashMismatch, notAFile }

public enum FrameCodec {
    public static let maxHeader = 65_536

    public static func encode(_ header: Header, body: Data = Data()) throws -> Data {
        var h = header
        h.size = body.isEmpty ? nil : body.count
        let json = try JSONEncoder().encode(h)
        guard json.count <= maxHeader, body.count <= bodyLimit(h.t) else { throw WireError.badFrame }
        var out = Data(capacity: 4 + json.count + body.count)
        withUnsafeBytes(of: UInt32(json.count).bigEndian) { out.append(contentsOf: $0) }
        out.append(json)
        out.append(body)
        return out
    }

    public static func headerLength(_ d: Data) throws -> Int {
        let n = d.reduce(0) { $0 << 8 | Int($1) }
        guard d.count == 4, n > 0, n <= maxHeader else { throw WireError.badFrame }
        return n
    }

    public static func header(_ d: Data) throws -> Header {
        guard let h = try? JSONDecoder().decode(Header.self, from: d) else { throw WireError.badFrame }
        guard (0...bodyLimit(h.t)).contains(h.size ?? 0) else { throw WireError.badFrame }
        return h
    }

    static func bodyLimit(_ type: String) -> Int {
        switch type {
        case "clip": 64 << 20
        case "chunk": 1 << 20
        default: 0
        }
    }
}
