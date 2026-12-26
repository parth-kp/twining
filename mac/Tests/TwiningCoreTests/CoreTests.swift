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
        let g = Gate(pinned: ["a"]), now = Date()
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
        let g = Gate(pinned: ["a"])
        let s = g.openPairing()
        g.closePairing()
        XCTAssertEqual(g.admit("b", secret: s), .denied)
        g.forget("a")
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

    func testNewestCopyWins() {
        func clip(_ s: String) -> Hub.Clip { .init(kind: "text", mime: "", name: "Text", data: Data(s.utf8)) }
        var n = Newest()
        let now = Clock.now
        XCTAssertTrue(n.arrived("1", clip("a"), at: now - 500))
        XCTAssertFalse(n.arrived("1", clip("a"), at: now), "the same copy by another way round")
        n.made(clip("b"), at: now - 100)
        XCTAssertFalse(n.arrived("2", clip("old"), at: now - 200))
        XCTAssertFalse(n.arrived("2", clip("old"), at: now), "still old when it comes back")
        XCTAssertEqual(n.live()?.data, Data("b".utf8))
        XCTAssertTrue(n.arrived("3", clip("c"), at: now - 100.5), "about the same moment")
        n.made(nil)
        XCTAssertNil(n.live(), "a secret is never sent")
        XCTAssertFalse(n.arrived("4", clip("d"), at: now - 50), "and isn't replaced by something older")
        n.made(clip("e"), at: now - 601)
        XCTAssertNil(n.live(), "ten minutes is too late")
    }

    func testDigits() {
        let d = Attempt.digits(listener: String(repeating: "11", count: 32), dialer: String(repeating: "22", count: 32), a: Data(repeating: 0x33, count: 32), b: Data(repeating: 0x44, count: 32))
        XCTAssertEqual(d, "650758")
    }

    func testDeviceNames() {
        XCTAssertEqual(SafeName.device("  Ann\n's Mac "), "Ann's Mac")
        XCTAssertLessThanOrEqual(SafeName.device(String(repeating: "👋", count: 40)).utf8.count, 63)
    }

    @MainActor func testKeepsPairingFromBefore() throws {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        let old = d.appendingPathComponent("peer.json")
        try Data(#"{"fingerprint":"ab","name":"Pixel 9"}"#.utf8).write(to: old)
        try Data().write(to: d.appendingPathComponent("paused"))
        let hub = try Hub(dir: d, downloads: d, name: "Mac")
        XCTAssertEqual(hub.devices.map(\.name), ["Pixel 9"])
        XCTAssertEqual(hub.devices.first?.icon, "phone")
        XCTAssertTrue(hub.paused)
        XCTAssertFalse(FileManager.default.fileExists(atPath: old.path))
        hub.setDevice("ab", name: "Work phone", icon: "work")
        XCTAssertEqual(try Hub(dir: d, downloads: d, name: "Mac").devices.map(\.name), ["Work phone"])
        hub.unpair("ab")
        XCTAssertEqual(try Hub(dir: d, downloads: d, name: "Mac").link, .unpaired)
    }
}
