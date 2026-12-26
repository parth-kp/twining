import AppKit
import SwiftUI
import TwiningCore

@main
@MainActor
enum Main {
    static let delegate = AppDelegate()
    static func main() {
        signal(SIGPIPE, SIG_IGN)
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        app.delegate = delegate
        app.run()
    }
}

@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate, NSPopoverDelegate, NSWindowDelegate, NSDraggingDestination {
    private var model: Model!
    private var item: NSStatusItem!
    private let popover = NSPopover()

    func applicationDidFinishLaunching(_: Notification) {
        do { model = try Model() } catch {
            let a = NSAlert(error: error)
            a.informativeText = "Twining couldn't read its settings in Application Support."
            a.runModal()
            return NSApp.terminate(nil)
        }
        item = NSStatusBar.system.statusItem(withLength: NSStatusItem.squareLength)
        item.button?.target = self
        item.button?.action = #selector(toggle)
        item.button?.sendAction(on: [.leftMouseDown, .rightMouseDown])
        // The status item's own window receives drags; the button does not.
        item.button?.window?.registerForDraggedTypes([.fileURL])
        item.button?.window?.delegate = self
        popover.behavior = .transient
        popover.delegate = self
        model.onChange = { [weak self] in self?.updateIcon() }
        updateIcon()
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.model.hub.start() }
        }
        model.start()
        if model.hub.link == .unpaired { DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { self.open() } }
    }

    func applicationShouldHandleReopen(_: NSApplication, hasVisibleWindows _: Bool) -> Bool {
        open()
        return false
    }

    @objc private func toggle() {
        if NSApp.currentEvent?.type == .rightMouseDown { return menu() }
        popover.isShown ? popover.performClose(nil) : open()
    }

    private func menu() {
        let m = NSMenu()
        m.addItem(withTitle: "Quit Twining", action: #selector(NSApplication.terminate), keyEquivalent: "q")
        item.menu = m
        item.button?.performClick(nil)
        item.menu = nil
    }

    private func open() {
        guard !popover.isShown, let b = item.button else { return }
        model.panelOpened()
        let host = NSHostingController(rootView: Panel(model: model))
        host.sizingOptions = .preferredContentSize
        popover.contentViewController = host
        popover.show(relativeTo: b.bounds, of: b, preferredEdge: .minY)
        popover.contentViewController?.view.window?.makeKey()
    }

    func popoverDidClose(_: Notification) {
        popover.contentViewController = nil
        model.panelClosed()
    }

    private func updateIcon() {
        let hub = model.hub
        item.button?.image = StrandIcon.menuBar(twined: hub.link == .connected && !hub.paused, apart: hub.link != .connected)
        let s = switch hub.link { case .unpaired: "not paired"; case .searching: "looking for \(hub.peer?.name ?? "phone")"; case .connected: hub.paused ? "paused" : "connected" }
        item.button?.setAccessibilityLabel("Twining, \(s)")
        item.button?.toolTip = "Twining, \(s)"
    }

    func draggingEntered(_ s: any NSDraggingInfo) -> NSDragOperation {
        open()
        return model.canDrop ? .copy : []
    }

    func performDragOperation(_ s: any NSDraggingInfo) -> Bool {
        guard let urls = s.draggingPasteboard.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] else { return false }
        return model.drop(urls)
    }
}
