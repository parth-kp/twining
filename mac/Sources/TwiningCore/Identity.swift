import CryptoKit
import Foundation
import Security

public func sha256Hex(_ d: Data) -> String {
    SHA256.hash(data: d).map { String(format: "%02x", $0) }.joined()
}

public struct Identity: @unchecked Sendable {
    public let secIdentity: SecIdentity
    public let fingerprint: String

    /// Kept in a 0600 file, not the keychain: ad-hoc signed builds change identity on every
    /// release, and the keychain would ask for the login password each time.
    public static func loadOrCreate(in dir: URL) throws -> Identity {
        let file = dir.appendingPathComponent("identity.json")
        if let d = try? Data(contentsOf: file), let s = try? JSONDecoder().decode(Stored.self, from: d) {
            return try make(s)
        }
        let key = P256.Signing.PrivateKey()
        let stored = Stored(key: key.x963Representation, cert: try selfSigned(key))
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        try writePrivate(JSONEncoder().encode(stored), to: file)
        return try make(stored)
    }

    private struct Stored: Codable { let key: Data, cert: Data }

    private static func make(_ s: Stored) throws -> Identity {
        let attrs = [kSecAttrKeyType: kSecAttrKeyTypeECSECPrimeRandom, kSecAttrKeyClass: kSecAttrKeyClassPrivate] as CFDictionary
        guard let cert = SecCertificateCreateWithData(nil, s.cert as CFData),
              let key = SecKeyCreateWithData(s.key as CFData, attrs, nil),
              let id = SecIdentityCreate(nil, cert, key) else { throw CocoaError(.fileReadCorruptFile) }
        return Identity(secIdentity: id, fingerprint: sha256Hex(s.cert))
    }

    private static func selfSigned(_ key: P256.Signing.PrivateKey) throws -> Data {
        func tlv(_ tag: UInt8, _ b: [UInt8]) -> [UInt8] {
            let n = b.count
            if n < 128 { return [tag, UInt8(n)] + b }
            if n < 256 { return [tag, 0x81, UInt8(n)] + b }
            return [tag, 0x82, UInt8(n >> 8), UInt8(n & 255)] + b
        }
        let ecdsaSha256 = tlv(0x30, [0x06, 8, 0x2a, 0x86, 0x48, 0xce, 0x3d, 4, 3, 2])
        let cn: [UInt8] = [0x06, 3, 0x55, 4, 3] + tlv(0x0c, Array("Twining".utf8))
        let name = tlv(0x30, tlv(0x31, tlv(0x30, cn)))
        let from = tlv(0x17, Array("250101000000Z".utf8))
        let to = tlv(0x17, Array("491231235959Z".utf8))
        var serial = [UInt8](UUID().uuidString.utf8.prefix(8))
        serial[0] = 1
        var tbs: [UInt8] = tlv(0xa0, [2, 1, 2])
        tbs += tlv(0x02, serial)
        tbs += ecdsaSha256
        tbs += name
        tbs += tlv(0x30, from + to)
        tbs += name
        tbs += [UInt8](key.publicKey.derRepresentation)
        let body = tlv(0x30, tbs)
        let sig = [UInt8](try key.signature(for: body).derRepresentation)
        return Data(tlv(0x30, body + ecdsaSha256 + tlv(0x03, [0] + sig)))
    }
}

func writePrivate(_ data: Data, to url: URL) throws {
    let tmp = url.deletingLastPathComponent().appendingPathComponent(".\(UUID().uuidString)")
    guard FileManager.default.createFile(atPath: tmp.path, contents: data, attributes: [.posixPermissions: 0o600]) else {
        throw CocoaError(.fileWriteUnknown)
    }
    guard rename(tmp.path, url.path) == 0 else { throw CocoaError(.fileWriteUnknown) }
}
