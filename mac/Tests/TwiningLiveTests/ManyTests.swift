import AppKit
import SwiftUI
import XCTest
@testable import Twining
@testable import TwiningCore

/// The real panel with several computers, which run as separate processes.
/// Run: TWINING_MANY=<output dir> TWINING_DIR=<state dir> TWINING_NAME=MacBook TWINING_BOARD=twining-test swift test --filter ManyTests
@MainActor
final class ManyTests: XCTestCase {
    private var out: URL!
    private let board = NSPasteboard(name: .init("twining-test"))
    private var all: [Other] = []

    private final class Other: @unchecked Sendable {
        let p = Process(), into = Pipe(), from = Pipe(), lock = NSLock(), dir: URL
        private var text = ""
        init(_ exe: URL, _ name: String, _ out: URL) throws {
            dir = out.appendingPathComponent(name)
            try? FileManager.default.removeItem(at: dir)
            p.executableURL = exe
            p.arguments = [dir.path + "/state", dir.path + "/down"]
            p.environment = ["TWINING_NAME": name]
            p.standardInput = into
            p.standardOutput = from
            from.fileHandleForReading.readabilityHandler = { [weak self] h in
                let s = String(decoding: h.availableData, as: UTF8.self)
                self?.lock.withLock { self?.text += s }
            }
            try p.run()
        }
        var log: String { lock.withLock { text } }
        func say(_ s: String) { into.fileHandleForWriting.write(Data((s + "\n").utf8)) }
        func value(_ key: String) -> String? { log.split(separator: "\n").last { $0.hasPrefix(key + " ") }.map { String($0.dropFirst(key.count + 1)) } }
    }

    override func tearDown() { for o in all { o.p.terminate() } }

    func testSeveralComputers() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let o = env["TWINING_MANY"], env["TWINING_DIR"] != nil, env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs TWINING_MANY") }
        out = URL(fileURLWithPath: o)
        _ = NSApplication.shared
        Theme.flat = true
        let exe = Bundle(for: Self.self).bundleURL.deletingLastPathComponent().appendingPathComponent("TwiningPeer")
        let studio = try Other(exe, "Studio PC", out), work = try Other(exe, "Work laptop", out), den = try Other(exe, "Den", out)
        all = [studio, work, den]
        let model = try Model()
        model.start()
        try await until("port") { model.hub.port != nil }
        model.panelOpened()

        // Found nearby and picked from the list.
        try await until("nearby") { model.hub.nearby.contains { $0.name == "Studio PC" } }
        try render(model, "1-add")
        model.hub.pair(with: model.hub.nearby.first { $0.name == "Studio PC" }!)
        try await compare(model, studio)
        try render(model, "2-compare")
        model.hub.confirm(true)
        try render(model, "3-waiting")
        studio.say("yes")
        try await until("paired") { model.hub.link == .connected }
        XCTAssertEqual(model.page, .home)
        try render(model, "4-one")

        // One connected device gets files without asking.
        let small = out.appendingPathComponent("Notes.txt")
        try Data("hi".utf8).write(to: small)
        copy { $0.writeObjects([small as NSURL]) }
        try await until("one device, no question") { studio.value("FILE") != nil }

        // The address someone types, and a computer that starts it.
        model.page = .add
        model.hub.pair(address: "127.0.0.1:\(work.value("PORT")!)")
        try await compare(model, work)
        work.say("yes")
        model.hub.confirm(true)
        try await until("second") { model.ready.count == 2 }
        model.page = .add
        XCTAssertNotNil(model.pairCode)
        den.say("dial 127.0.0.1 \(model.hub.port!)")
        try await compare(model, den)
        model.hub.confirm(true)
        den.say("yes")
        try await until("third") { model.ready.count == 3 }
        XCTAssertNil(model.pairCode, "nobody else can pair now")

        copy { $0.setString("to everyone", forType: .string) }
        try await until("everyone") { self.all.allSatisfy { $0.log.contains("CLIP text 11 to everyone") } }
        den.say("text from the den")
        try await until("passed on") { self.board.string(forType: .string) == "from the den" && studio.log.contains("from the den") && work.log.contains("from the den") }
        try await Task.sleep(for: .seconds(1.2))
        for o in [studio, work] { XCTAssertEqual(o.log.components(separatedBy: "from the den").count, 2, "exactly once") }
        XCTAssertFalse(den.log.contains("CLIP text 12"), "not echoed")
        try render(model, "5-three")

        // Several connected: nothing moves until someone chooses.
        let video = out.appendingPathComponent("Holiday video.mov")
        FileManager.default.createFile(atPath: video.path, contents: nil)
        try FileHandle(forWritingTo: video).truncate(atOffset: 300_000_000)
        XCTAssertTrue(model.drop([video]))
        try await Task.sleep(for: .seconds(0.5))
        XCTAssertTrue(model.hub.moving.isEmpty && !model.large.isEmpty)
        let ids = Set(model.hub.devices.filter { $0.name != "Den" }.map(\.id))
        model.chosen = ids
        try render(model, "6-choose")
        model.sendLarge()
        try await until("two at once") { model.hub.moving.count == 2 }
        try render(model, "7-sending")
        try await until("arrived", seconds: 40) { studio.value("FILE")?.hasSuffix("video.mov") == true && work.value("FILE")?.hasSuffix("video.mov") == true }
        XCTAssertNil(den.value("FILE"))
        XCTAssertTrue(model.drop([small]))
        XCTAssertEqual(model.chosen, ids, "the last choice is remembered")
        model.keepLarge()

        den.p.terminate()
        try await until("away") { model.ready.count == 2 }
        let d = model.hub.devices.first { $0.name == "Den" }!
        model.hub.setDevice(d.id, name: "Kids' PC", icon: "game")
        try render(model, "8-two-of-three")
        model.page = .settings
        try render(model, "9-settings")
        model.page = .device(d.id)
        try render(model, "10-device")
        model.page = .me
        try render(model, "11-me")
        model.hub.setMe(name: "Ann's Mac", icon: "heart")
        try await until("renamed over there") { studio.value("DEVICES") == "Ann's Mac=connected" }
        model.page = .device(d.id)
        model.hub.unpair(d.id)
        XCTAssertEqual(model.page, .settings)
        XCTAssertEqual(model.hub.devices.count, 2)
        model.page = .home
        model.hub.setPaused(true)
        try await until("they see the pause") { studio.value("DEVICES") == "Ann's Mac=connected:paused" }
        copy { $0.setString("kept to myself", forType: .string) }
        try await Task.sleep(for: .seconds(1))
        model.hub.setPaused(false)
        try await Task.sleep(for: .seconds(1))
        XCTAssertFalse(studio.log.contains("kept to myself") || work.log.contains("kept to myself"))
        try? FileManager.default.removeItem(at: video)
    }

    private func compare(_ model: Model, _ o: Other) async throws {
        try await until("number") { if case .compare = model.hub.pairing { o.value("DIGITS") != nil } else { false } }
        guard case .compare(let d, _) = model.hub.pairing else { return XCTFail() }
        XCTAssertEqual(d, o.value("DIGITS"))
    }

    private func copy(_ f: (NSPasteboard) -> Void) {
        board.clearContents()
        f(board)
    }

    private func until(_ what: String, seconds: Double = 12, _ ok: () -> Bool) async throws {
        let end = Date().addingTimeInterval(seconds)
        while !ok() {
            guard Date() < end else { XCTFail("timed out: \(what)\n" + all.map { $0.log.suffix(400) }.joined(separator: "\n--\n")); throw CancellationError() }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    private func render(_ model: Model, _ name: String) throws {
        for (suffix, look) in [("", NSAppearance.Name.aqua), ("-dark", .darkAqua)] {
            let host = NSHostingView(rootView: Panel(model: model).background(Color(nsColor: .windowBackgroundColor)))
            let w = NSWindow(contentRect: .init(x: 0, y: 0, width: 300, height: 600), styleMask: .borderless, backing: .buffered, defer: false)
            w.isReleasedWhenClosed = false
            w.appearance = NSAppearance(named: look)
            w.contentView = host
            w.setContentSize(host.fittingSize)
            host.layoutSubtreeIfNeeded()
            RunLoop.main.run(until: Date().addingTimeInterval(0.05))
            let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds)!
            host.cacheDisplay(in: host.bounds, to: rep)
            try rep.representation(using: .png, properties: [:])!.write(to: out.appendingPathComponent("\(name)\(suffix).png"))
        }
    }
}
