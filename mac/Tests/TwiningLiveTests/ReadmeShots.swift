import AppKit
import SwiftUI
import XCTest
@testable import Twining
@testable import TwiningCore

/// Retakes the pictures in the README from the real apps. Shows a window on screen for about a minute.
/// Run: TWINING_README=<output dir> TWINING_DIR=<state dir> TWINING_NAME=MacBook TWINING_BOARD=twining-test swift test --filter ReadmeShots
@MainActor
final class ReadmeShots: XCTestCase {
    private var out = ""
    private let board = NSPasteboard(name: .init("twining-test"))
    private var back: NSWindow!
    private let popover = NSPopover()

    func testShots() async throws {
        let env = ProcessInfo.processInfo.environment
        guard let o = env["TWINING_README"], let dir = env["TWINING_DIR"], env["TWINING_BOARD"] == "twining-test" else { throw XCTSkip("needs TWINING_README") }
        out = o
        _ = NSApplication.shared
        adb("shell pm clear app.twining; adb shell pm grant app.twining android.permission.POST_NOTIFICATIONS; adb shell cmd uimode night no; adb shell settings put global sysui_demo_allowed 1")
        for c in ["enter", "clock -e hhmm 0941", "battery -e level 100 -e plugged false", "network -e wifi show -e level 4 -e fully true", "network -e mobile hide", "notifications -e visible false"] {
            adb("shell am broadcast -a com.android.systemui.demo -e command \(c)")
        }
        let model = try Model()
        model.start()
        try await until { model.hub.port != nil }
        model.panelOpened()
        let code = try XCTUnwrap(model.pairCode)
        backdrop(model)
        model.pairCode = "twining://pair?v=1&h=10.0.0.2&p=47811&f=\(String(repeating: "5a", count: 32))&s=not-a-real-secret-code&n=MacBook"
        try await wait(1)
        try snap("mac-pairing")
        adb("shell \"am start -W -n app.twining/.MainActivity --es pair '\(code.replacingOccurrences(of: "h=[^&]*", with: "h=10.0.2.2", options: .regularExpression))'\"")
        try await until { model.hub.link == .connected }
        try await wait(1.5)
        adb("shell input tap 940 196")
        try await wait(4)
        adb("shell input tap 540 2185")
        try await wait(1)

        board.clearContents()
        board.setString("14 Harbour Street, 7 pm", forType: .string)
        try await until { model.hub.last?.outgoing == true }
        try await wait(1.6)
        adb("exec-out screencap -p > '\(out)/phone-connected.png'")
        try snap("mac-connected")
        try await wait(6)

        adb("shell sh /data/local/tmp/tap.sh 'text=\\\"Send files\\\"'")
        try await wait(1.5)
        adb("shell sh /data/local/tmp/tap.sh Harbour.mov")
        try await until(30) { model.hub.moving.first.map { Double($0.done) / Double($0.total) > 0.5 } ?? false }
        let phone = Process()
        phone.executableURL = URL(fileURLWithPath: "/bin/sh")
        phone.arguments = ["-c", "adb exec-out screencap -p > '\(out)/phone-sending.png'"]
        try phone.run()
        try snap("mac-receiving")
        phone.waitUntilExit()
        try await until(30) { model.hub.last?.name == "Harbour.mov" }

        let pass = URL(fileURLWithPath: dir).appendingPathComponent("Boarding pass.pdf")
        try Data(count: 184_000).write(to: pass)
        adb("shell am broadcast -a com.android.systemui.demo -e command notifications -e visible true")
        board.clearContents()
        board.writeObjects([pass as NSURL])
        try await until { model.hub.last?.name == "Boarding pass.pdf" }
        try await wait(1)
        adb("shell cmd uimode night yes")
        try await wait(2.5)
        adb("exec-out screencap -p > '\(out)/phone-dark.png'; adb shell cmd uimode night no; adb shell cmd statusbar expand-notifications")
        try await wait(2.5)
        adb("exec-out screencap -p > '\(out)/shade.png'; adb shell cmd statusbar expand-settings")
        try await wait(2.5)
        adb("exec-out screencap -p > '\(out)/tile.png'; adb shell cmd statusbar collapse; adb shell am broadcast -a com.android.systemui.demo -e command exit")
        popover.close()
        back.close()
    }

    private func backdrop(_ model: Model) {
        let s = NSScreen.main!.visibleFrame
        back = NSWindow(contentRect: .init(x: s.minX + 60, y: s.maxY - 620, width: 460, height: 600), styleMask: .borderless, backing: .buffered, defer: false)
        back.isReleasedWhenClosed = false
        back.level = .floating
        back.contentView = NSHostingView(rootView: LinearGradient(colors: [Color(red: 0.24, green: 0.33, blue: 0.95), Color(red: 0.38, green: 0.47, blue: 1)], startPoint: .top, endPoint: .bottom))
        back.orderFrontRegardless()
        let host = NSHostingController(rootView: Panel(model: model))
        host.sizingOptions = .preferredContentSize
        popover.contentViewController = host
        popover.appearance = NSAppearance(named: .darkAqua)
        popover.animates = false
        popover.behavior = .applicationDefined
        popover.show(relativeTo: .init(x: 220, y: 575, width: 20, height: 10), of: back.contentView!, preferredEdge: .minY)
    }

    private func snap(_ name: String) throws {
        RunLoop.main.run(until: Date().addingTimeInterval(0.05))
        let v = popover.contentViewController!.view
        let r = v.window!.convertToScreen(v.convert(v.bounds, to: nil)), top = NSScreen.screens[0].frame.maxY
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/usr/sbin/screencapture")
        p.arguments = ["-x", "-R", "\(Int(r.minX) - 33),\(Int(top - r.maxY) - 22),366,\(Int(r.height) + 62)", "\(out)/\(name).png"]
        try p.run()
        p.waitUntilExit()
        print("SHOT \(name) panel height \(Int(r.height))")
    }

    private func wait(_ s: Double) async throws { try await Task.sleep(for: .seconds(s)) }

    private func until(_ seconds: Double = 15, _ ok: () -> Bool) async throws {
        let end = Date().addingTimeInterval(seconds)
        while !ok() {
            guard Date() < end else { XCTFail("timed out"); throw CancellationError() }
            try await Task.sleep(for: .milliseconds(20))
        }
    }

    private func adb(_ args: String) {
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/sh")
        p.arguments = ["-c", "adb \(args)"]
        p.standardError = FileHandle.nullDevice
        if !args.contains("screencap") { p.standardOutput = FileHandle.nullDevice }
        try? p.run()
        p.waitUntilExit()
    }
}
