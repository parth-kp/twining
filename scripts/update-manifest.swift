// Writes the signed update.json that installed apps check once a day.
// swift scripts/update-manifest.swift <key file> <tag or base URL> <dmg> <version> <build> <apk> <version> <code> <out>
import CryptoKit
import Foundation

let a = Array(CommandLine.arguments.dropFirst())
guard a.count == 9 else { fatalError("expected 9 arguments") }
let base = a[1].contains("://") ? a[1] : "https://github.com/parth-kp/twining/releases/download/\(a[1])"

func entry(_ path: String, _ version: String, _ number: (String, String)) throws -> [String: Any] {
    let u = URL(fileURLWithPath: path)
    let sum = SHA256.hash(data: try Data(contentsOf: u)).map { String(format: "%02x", $0) }.joined()
    return ["version": version, number.0: Int(number.1)!, "url": "\(base)/\(u.lastPathComponent)", "sha256": sum]
}

let payload = try JSONSerialization.data(withJSONObject: [
    "mac": entry(a[2], a[3], ("build", a[4])),
    "android": entry(a[5], a[6], ("code", a[7])),
], options: [.sortedKeys, .withoutEscapingSlashes])
let key = try Curve25519.Signing.PrivateKey(rawRepresentation: Data(base64Encoded: String(contentsOfFile: a[0], encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines))!)
let out = ["payload": String(decoding: payload, as: UTF8.self), "sig": try key.signature(for: payload).base64EncodedString()]
try JSONSerialization.data(withJSONObject: out, options: [.sortedKeys, .withoutEscapingSlashes]).write(to: URL(fileURLWithPath: a[8]))
print(out["payload"]!)
