import CryptoKit
import XCTest
@testable import Twining

final class UpdaterTests: XCTestCase {
    func testOnlyOurSignatureCounts() throws {
        let ours = Curve25519.Signing.PrivateKey(), other = Curve25519.Signing.PrivateKey()
        let payload = #"{"mac":{"version":"9.0","build":9,"url":"https://example.com/t.dmg","sha256":"ab"},"android":{}}"#
        func envelope(_ p: String, _ k: Curve25519.Signing.PrivateKey) throws -> Data {
            try JSONEncoder().encode(["payload": p, "sig": k.signature(for: Data(payload.utf8)).base64EncodedString()])
        }
        let key = ours.publicKey.rawRepresentation.base64EncodedString()
        XCTAssertEqual(try Updater.open(envelope(payload, ours), key: key).build, 9)
        XCTAssertThrowsError(try Updater.open(envelope(payload, other), key: key))
        XCTAssertThrowsError(try Updater.open(envelope(payload.replacingOccurrences(of: "ab", with: "cd"), ours), key: key))
        XCTAssertThrowsError(try Updater.open(envelope(payload, ours)), "the built-in key is a different one")
    }
}
