import XCTest
@testable import TwiningCore

final class CoreTests: XCTestCase {
    func testFrameRoundTrip() throws {
        var h = Header("clip", id: "x")
        h.kind = "text"
        let d = try FrameCodec.encode(h, body: Data("hé".utf8))
        let n = try FrameCodec.headerLength(d.prefix(4))
        let back = try FrameCodec.header(d.dropFirst(4).prefix(n))
        XCTAssertEqual(back.kind, "text")
        XCTAssertEqual(back.size, 3)
        XCTAssertEqual(d.suffix(3), Data("hé".utf8))
    }

    func testFrameLimits() {
        XCTAssertThrowsError(try FrameCodec.headerLength(Data([0, 0, 0, 0])))
        XCTAssertThrowsError(try FrameCodec.headerLength(Data([0, 1, 0, 1])))
        XCTAssertThrowsError(try FrameCodec.header(Data(#"{"t":"clip","size":67108865}"#.utf8)))
        XCTAssertThrowsError(try FrameCodec.header(Data(#"{"t":"clip","size":-1}"#.utf8)))
        XCTAssertThrowsError(try FrameCodec.header(Data(#"{"t":"hello","size":1}"#.utf8)))
    }

    func testGateRefusesStrangersUnlessPairing() {
        let g = Gate(pinned: "a"), now = Date()
        XCTAssertTrue(g.mayHandshake("a"))
        XCTAssertFalse(g.mayHandshake("b"))
        XCTAssertEqual(g.admit("a", secret: nil), .known)
        XCTAssertEqual(g.admit("b", secret: nil), .denied)
        let s = g.openPairing(now: now)
        XCTAssertTrue(g.mayHandshake("b", now: now))
        XCTAssertEqual(g.admit("b", secret: "wrong", now: now), .denied)
        XCTAssertEqual(g.admit("b", secret: s, now: now.addingTimeInterval(121)), .denied)
        XCTAssertFalse(g.mayHandshake("b", now: now.addingTimeInterval(121)))
        XCTAssertEqual(g.admit("b", secret: s, now: now), .paired)
        XCTAssertEqual(g.admit("c", secret: s, now: now), .denied, "a code works once")
        XCTAssertFalse(g.mayHandshake("c", now: now))
    }

    func testForgetAndClose() {
        let g = Gate(pinned: "a")
        let s = g.openPairing()
        g.closePairing()
        XCTAssertEqual(g.admit("b", secret: s), .denied)
        g.forget()
        XCTAssertEqual(g.admit("a", secret: nil), .denied)
    }

    func testSafeNames() {
        XCTAssertEqual(SafeName.clean("../../etc/passwd"), "passwd")
        XCTAssertEqual(SafeName.clean("a\\b\\c.txt"), "c.txt")
        XCTAssertEqual(SafeName.clean(".."), "file")
        XCTAssertEqual(SafeName.clean(""), "file")
        XCTAssertEqual(SafeName.clean(".zshrc"), "zshrc")
        XCTAssertEqual(SafeName.clean("a:b\n.txt"), "a_b_.txt")
        let long = SafeName.clean(String(repeating: "é", count: 400) + ".pdf")
        XCTAssertTrue(long.hasSuffix(".pdf") && long.utf8.count <= 200)
    }

    func testNeverOverwrites() throws {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        try Data().write(to: d.appendingPathComponent("a.txt"))
        XCTAssertEqual(SafeName.free("a.txt", in: d).lastPathComponent, "a 2.txt")
    }

    func testIdentityPersistsPrivately() throws {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        let a = try Identity.loadOrCreate(in: d), b = try Identity.loadOrCreate(in: d)
        XCTAssertEqual(a.fingerprint, b.fingerprint)
        let mode = try FileManager.default.attributesOfItem(atPath: d.appendingPathComponent("identity.json").path)[.posixPermissions] as? Int
        XCTAssertEqual(mode, 0o600)
    }

    func testPairLinkEscapes() {
        let u = PairLink.make(hosts: ["10.0.0.2", "192.168.1.4"], port: 1, fingerprint: "ab", secret: "s-_", name: "Mac & Co+")
        let q = URLComponents(string: u)!.queryItems!
        XCTAssertEqual(q.first { $0.name == "n" }?.value, "Mac & Co+")
        XCTAssertTrue(u.contains("%2B"))
    }
}
