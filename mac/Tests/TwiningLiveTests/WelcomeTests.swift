import CoreImage
import SwiftUI
import XCTest
@testable import Twining

@MainActor
final class WelcomeTests: XCTestCase {
    /// Plays the intro without a screen, then checks the code it ends on is one a phone can read.
    func testIntroEndsOnAScannableCode() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let o = env["TWINING_WELCOME"], env["TWINING_DIR"] != nil, env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs TWINING_WELCOME, TWINING_DIR and TWINING_BOARD") }
        _ = NSApplication.shared
        let model = try Model()
        model.start()
        for _ in 0..<50 where model.hub.port == nil { try await Task.sleep(for: .milliseconds(100)) }
        let show = Show(model: model, calm: false)
        var frame = 0
        for s in [0.9, 1.95, 3.25, 3.8, 5.3, 6.2, 7.2, 8.2, 9.2, 10.35, 10.8, 15] {
            while Double(frame) / 60 < s { show.advance(1.0 / 60); frame += 1 }
            try shoot(model, show, String(format: "%@/w-%04d.png", o, Int(s * 100)))
        }
        XCTAssertEqual(show.phase, .pair)
        let img = CIImage(contentsOf: URL(fileURLWithPath: o + "/w-1500.png"))!
        let read = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])!.features(in: img).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first
        XCTAssertNotNil(model.pairCode)
        XCTAssertEqual(read, model.pairCode)
    }

    func testFinishingHandsOverToTheMenuBar() async throws {
        let env = ProcessInfo.processInfo.environment
        guard env["TWINING_WELCOME"] != nil, let dir = env["TWINING_DIR"], env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs TWINING_WELCOME, TWINING_DIR and TWINING_BOARD") }
        try? FileManager.default.removeItem(atPath: dir + "/welcomed")
        let app = AppDelegate()
        _ = NSApplication.shared
        app.applicationDidFinishLaunching(Notification(name: NSApplication.didFinishLaunchingNotification))
        try await Task.sleep(for: .seconds(1.2))
        XCTAssertNotNil(app.welcome)
        app.finishWelcome()
        try await Task.sleep(for: .seconds(1.2))
        XCTAssertNil(app.welcome)
        XCTAssertTrue(app.popover.isShown)
        XCTAssertNotNil(app.model.pairCode, "the panel still offers a code")
        XCTAssertTrue(app.model.welcomed)
        app.popover.close()
    }

    func testAnotherComputerDuringTheIntro() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let o = env["TWINING_WELCOME"], let dir = env["TWINING_DIR"], env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs TWINING_WELCOME, TWINING_DIR and TWINING_BOARD") }
        try? FileManager.default.removeItem(atPath: dir + "/welcomed")
        let app = AppDelegate()
        _ = NSApplication.shared
        app.applicationDidFinishLaunching(Notification(name: NSApplication.didFinishLaunchingNotification))
        try await Task.sleep(for: .seconds(1))
        XCTAssertNotNil(app.welcome)
        app.model.panelOpened() // As the intro does when it reaches the code.
        let p = Process(), into = Pipe()
        p.executableURL = Bundle(for: Self.self).bundleURL.deletingLastPathComponent().appendingPathComponent("TwiningPeer")
        p.arguments = [o + "/other/state", o + "/other/down"]
        p.standardInput = into
        p.standardOutput = FileHandle.nullDevice
        try p.run()
        defer { p.terminate() }
        try await Task.sleep(for: .seconds(0.7))
        into.fileHandleForWriting.write(Data("dial 127.0.0.1 \(app.model.hub.port!)\n".utf8))
        for _ in 0..<40 where !app.popover.isShown { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertNil(app.welcome)
        XCTAssertTrue(app.popover.isShown)
        guard case .compare = app.model.hub.pairing else { return XCTFail("the numbers are gone: \(app.model.hub.pairing)") }
        app.model.hub.confirm(true)
        into.fileHandleForWriting.write(Data("yes\n".utf8))
        for _ in 0..<40 where app.model.hub.link != .connected { try await Task.sleep(for: .milliseconds(100)) }
        XCTAssertEqual(app.model.hub.link, .connected)
        app.popover.close()
        app.model.hub.unpair(app.model.hub.devices[0].id)
    }

    private func shoot(_ m: Model, _ s: Show, _ path: String) throws {
        let r = ImageRenderer(content: Welcome(model: m, show: s) {})
        r.scale = 1
        let png = NSBitmapImageRep(cgImage: try XCTUnwrap(r.cgImage)).representation(using: .png, properties: [:])
        try XCTUnwrap(png).write(to: URL(fileURLWithPath: path))
    }
}
