// Writes the signed update.json that installed apps check once a day.
// swift scripts/update-manifest.swift <key file> <tag or base URL> <dmg> <version> <build> <apk> <version> <code> <out> [<windows setup> <version>]
import CryptoKit
import Foundation

let a = Array(CommandLine.arguments.dropFirst())
guard a.count == 9 || a.count == 11 else { fatalError("expected 9 or 11 arguments") }
let base = a[1].contains("://") ? a[1] : "https://github.com/parth-kp/twining/releases/download/\(a[1])"

func entry(_ path: String, _ version: String, _ number: (String, String)? = nil) throws -> [String: Any] {
    let u = URL(fileURLWithPath: path)
    let sum = SHA256.hash(data: try Data(contentsOf: u)).map { String(format: "%02x", $0) }.joined()
    var e: [String: Any] = ["version": version, "url": "\(base)/\(u.lastPathComponent)", "sha256": sum]
    if let number { e[number.0] = Int(number.1)! }
    return e
}

var parts = try [
    "mac": entry(a[2], a[3], ("build", a[4])),
    "android": entry(a[5], a[6], ("code", a[7])),
]
if a.count == 11 { parts["windows"] = try entry(a[9], a[10]) }
let payload = try JSONSerialization.data(withJSONObject: parts, options: [.sortedKeys, .withoutEscapingSlashes])
let key = try Curve25519.Signing.PrivateKey(rawRepresentation: Data(base64Encoded: String(contentsOfFile: a[0], encoding: .utf8).trimmingCharacters(in: .whitespacesAndNewlines))!)
let out = ["payload": String(decoding: payload, as: UTF8.self), "sig": try key.signature(for: payload).base64EncodedString()]
try JSONSerialization.data(withJSONObject: out, options: [.sortedKeys, .withoutEscapingSlashes]).write(to: URL(fileURLWithPath: a[8]))
print(out["payload"]!)
