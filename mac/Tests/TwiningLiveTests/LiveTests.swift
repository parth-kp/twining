import AppKit
import SwiftUI
import XCTest
@testable import Twining
@testable import TwiningCore

/// The real Mac model and panel against the debug APK on a running emulator or USB phone with adb.
/// Run: TWINING_LIVE=<output dir> TWINING_DIR=<state dir> TWINING_BOARD=twining-test swift test --filter LiveTests
@MainActor
final class LiveTests: XCTestCase {
    private var out: URL!
    private let board = NSPasteboard(name: .init("twining-test"))

    func testEverything() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let o = env["TWINING_LIVE"], env["TWINING_DIR"] != nil, env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs a device") }
        out = URL(fileURLWithPath: o)
        _ = NSApplication.shared
        adb("shell pm clear app.twining")
        adb("shell rm -rf /sdcard/Download/*") // Each run leaves 400 MB there.
        adb("shell pm grant app.twining android.permission.POST_NOTIFICATIONS")

        let model = try Model()
        model.start()
        try await until("port") { model.hub.port != nil }
        model.panelOpened()
        XCTAssertNotNil(model.pairCode)
        let shot = try render(model, "1-pairing")
        let qr = CIDetector(ofType: CIDetectorTypeQRCode, context: nil, options: [CIDetectorAccuracy: CIDetectorAccuracyHigh])!
            .features(in: CIImage(contentsOf: shot)!).compactMap { ($0 as? CIQRCodeFeature)?.messageString }.first
        XCTAssertEqual(qr, model.pairCode, "the drawn code scans")
        let code = try XCTUnwrap(qr).replacingOccurrences(of: "h=[^&]*", with: "h=10.0.2.2", options: .regularExpression)
        adb("shell am start -W -n app.twining/.MainActivity --es pair '\(code)'")
        try await until("connected") { model.hub.link == .connected }
        try await Task.sleep(for: .seconds(1.5))
        try await until("still connected") { model.hub.link == .connected }
        try render(model, "2-connected")

        model.page = .settings
        try render(model, "2-settings")
        model.page = .home

        // Send files on the phone: the photo is saved, and can be pasted as a picture or as a file.
        let tap = out.appendingPathComponent("tap.sh")
        try """
        for i in 1 2 3; do
          uiautomator dump /sdcard/ui.xml >/dev/null 2>&1
          at=$(sed 's/></>\\n</g' /sdcard/ui.xml | grep -iF "$1" | head -1 | sed -n 's/.*bounds="\\[\\([0-9]*\\),\\([0-9]*\\)\\]\\[\\([0-9]*\\),\\([0-9]*\\)\\]".*/\\1 \\2 \\3 \\4/p')
          [ -n "$at" ] && break
          sleep 0.5
        done
        set -- $at
        input tap $((($1 + $3) / 2)) $((($2 + $4) / 2))
        """.write(to: tap, atomically: true, encoding: .utf8)
        adb("push '\(tap.path)' /data/local/tmp/tap.sh")
        adb("push '\(shot.path)' /sdcard/Download/shared.png")
        adb("shell content call --uri content://media --method scan_volume --arg external_primary")
        adb("shell input tap 940 196") // Skip the intro
        try await Task.sleep(for: .seconds(4))
        adb("shell sh /data/local/tmp/tap.sh 'Start using Twining'")
        try await Task.sleep(for: .seconds(1))
        adb("exec-out screencap -p", to: "phone-main.png")
        let folder = out.appendingPathComponent("Chosen folder")
        model.save(to: folder)
        adb("shell sh /data/local/tmp/tap.sh 'Send files'")
        try await Task.sleep(for: .seconds(1.5))
        adb("exec-out screencap -p", to: "phone-picker.png")
        adb("shell sh /data/local/tmp/tap.sh shared.png")
        try await until("photo saved") { model.hub.last?.url != nil }
        XCTAssertEqual(try Data(contentsOf: folder.appendingPathComponent("shared.png")), try Data(contentsOf: shot))
        try await until("photo copied") { self.board.data(forType: .png) != nil }
        XCTAssertEqual((board.readObjects(forClasses: [NSURL.self]) as? [URL])?.first?.lastPathComponent, "shared.png")
        try render(model, "2-photo")

        // Copy on the Mac.
        adb("shell input keyevent HOME")
        copy { $0.setString("copied on the mac", forType: .string) }
        let start = Date()
        try await until("text sent") { model.hub.last?.outgoing == true }
        print("LIVE copy to phone acknowledged in \(Int(Date().timeIntervalSince(start) * 1000)) ms, including the clipboard check")
        try render(model, "3-sent")

        // Send the phone's clipboard back. It must land here and must not bounce.
        board.clearContents()
        board.setString("placeholder", forType: .string)
        try await Task.sleep(for: .seconds(1.5))
        adb("shell am start -n app.twining/.SendActivity -a app.twining.CLIPBOARD")
        try await until("text back") { model.hub.last?.outgoing == false }
        XCTAssertEqual(board.string(forType: .string), "placeholder")
        try await Task.sleep(for: .seconds(1.5))
        XCTAssertEqual(model.hub.last?.outgoing, false, "received text is not echoed")

        // Secrets stay here.
        let before = model.hub.last
        copy { $0.setString("hunter2", forType: .string); $0.setData(Data(), forType: .init("org.nspasteboard.ConcealedType")) }
        try await Task.sleep(for: .seconds(1.5))
        XCTAssertEqual(model.hub.last, before, "concealed item is not sent")

        // Paused copies stay here, even after resuming.
        model.hub.setPaused(true)
        copy { $0.setString("private", forType: .string) }
        try await Task.sleep(for: .seconds(1))
        try render(model, "4-paused")
        XCTAssertTrue(try Model().hub.paused, "a restart keeps it paused")
        model.hub.setPaused(false)
        try await Task.sleep(for: .seconds(1.2))
        XCTAssertEqual(model.hub.last, before, "a copy made while paused is not sent")

        // Files, as Finder copies them.
        let small = out.appendingPathComponent("Notes.txt")
        try Data("hi".utf8).write(to: small)
        copy { $0.writeObjects([small as NSURL]) }
        try await until("small file") { model.hub.last?.name == "Notes.txt" }
        let big = out.appendingPathComponent("Holiday video.mov")
        try Data(count: 400_000_000).write(to: big)
        copy { $0.writeObjects([big as NSURL]) }
        try await until("held back") { !model.large.isEmpty }
        XCTAssertTrue(model.hub.moving.isEmpty)
        try render(model, "5-large")
        model.sendLarge()
        try await until("moving") { (model.hub.moving.first?.rate ?? 0) > 0 }
        try render(model, "6-sending")
        adb("shell am start -n app.twining/.MainActivity")
        try await Task.sleep(for: .seconds(0.4))
        adb("exec-out screencap -p", to: "phone-receiving.png")
        try await until("big file", seconds: 60) { model.hub.last?.name == "Holiday video.mov" }
        try await Task.sleep(for: .seconds(1))
        adb("exec-out screencap -p", to: "phone-received.png")
        adb("shell cmd uimode night yes")
        try await Task.sleep(for: .seconds(2))
        adb("exec-out screencap -p", to: "phone-dark.png")
        adb("shell cmd uimode night no")
        try? FileManager.default.removeItem(at: big)

        // The phone disappears, and the last copy catches up when it returns.
        adb("shell am force-stop app.twining")
        try await until("lost") { model.hub.link == .searching }
        try render(model, "7-searching")
        copy { $0.setString("copied while away", forType: .string) }
        try await Task.sleep(for: .seconds(1))
        adb("shell am start -n app.twining/.MainActivity")
        try await until("caught up") { model.hub.last?.kind == .text && model.hub.last?.size == 17 }
    }

    private func copy(_ f: (NSPasteboard) -> Void) {
        board.clearContents()
        f(board)
    }

    private func until(_ what: String, seconds: Double = 15, _ ok: () -> Bool) async throws {
        let end = Date().addingTimeInterval(seconds)
        while !ok() {
            guard Date() < end else { XCTFail("timed out: \(what)"); throw CancellationError() }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    @discardableResult
    private func render(_ model: Model, _ name: String) throws -> URL {
        var url: URL!
        for (suffix, look) in [("", NSAppearance.Name.aqua), ("-dark", .darkAqua)] {
            let host = NSHostingView(rootView: Panel(model: model).background(Color(nsColor: .windowBackgroundColor)))
            let w = NSWindow(contentRect: .init(x: 0, y: 0, width: 300, height: 600), styleMask: .borderless, backing: .buffered, defer: false)
            w.isReleasedWhenClosed = false
            w.appearance = NSAppearance(named: look)
            w.contentView = host
            w.setContentSize(host.fittingSize)
            if ProcessInfo.processInfo.environment["TWINING_SCREEN"] != nil, suffix.isEmpty, name != "1-pairing" { try photograph(w, name) }
            host.layoutSubtreeIfNeeded()
            RunLoop.main.run(until: Date().addingTimeInterval(0.05))
            let rep = host.bitmapImageRepForCachingDisplay(in: host.bounds)!
            host.cacheDisplay(in: host.bounds, to: rep)
            let u = out.appendingPathComponent("mac-\(name)\(suffix).png")
            try rep.representation(using: .png, properties: [:])!.write(to: u)
            url = url ?? u
        }
        return url
    }

    /// Glass is only drawn on a real screen, so TWINING_SCREEN=1 also shows each panel for a moment and photographs it.
    private func photograph(_ w: NSWindow, _ name: String) throws {
        w.setFrameOrigin(.init(x: 200, y: 300))
        w.level = .floating
        w.orderFrontRegardless()
        RunLoop.main.run(until: Date().addingTimeInterval(0.6))
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/sbin/screencapture")
        p.arguments = ["-x", "-o", "-l", "\(w.windowNumber)", out.appendingPathComponent("screen-\(name).png").path]
        try p.run()
        p.waitUntilExit()
        w.orderOut(nil)
    }

    private func adb(_ args: String, to file: String? = nil) {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/sh")
        p.arguments = ["-c", args.hasPrefix("shell ") ? "adb shell \"\(args.dropFirst(6))\"" : "adb \(args)"]
        let dest = file.map { out.appendingPathComponent($0) }
        if let dest { FileManager.default.createFile(atPath: dest.path, contents: nil) }
        p.standardOutput = dest.flatMap { try? FileHandle(forWritingTo: $0) } ?? FileHandle.nullDevice
        p.standardError = FileHandle.nullDevice
        try? p.run()
        p.waitUntilExit()
    }
}
