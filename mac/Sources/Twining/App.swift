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
    private(set) var model: Model!
    private var item: NSStatusItem!
    let popover = NSPopover()
    private(set) var welcome: NSWindow?
    private var show: Show?
    private var leaving = false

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
        model.onChange = { [weak self] in
            self?.updateIcon()
            self?.keepOpen()
            self?.leaveIntro()
        }
        model.onFolderChosen = { [weak self] in self?.open() }
        updateIcon()
        NSWorkspace.shared.notificationCenter.addObserver(forName: NSWorkspace.didWakeNotification, object: nil, queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.model.hub.start() }
        }
        model.start()
        model.updater.isIdle = { [weak self] in self.map { !$0.popover.isShown && $0.welcome == nil && !$0.model.choosingFolder && !$0.model.hub.isBusy } ?? false }
        model.updater.start()
        if model.hub.link == .unpaired, !CommandLine.arguments.contains("--updated") {
            DispatchQueue.main.asyncAfter(deadline: .now() + 0.5) { self.model.welcomed ? self.open() : self.openWelcome() }
        }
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
        if model.hub.link == .unpaired { m.addItem(withTitle: "Watch Intro", action: #selector(openWelcome), keyEquivalent: "").target = self }
        m.addItem(withTitle: "Quit Twining", action: #selector(NSApplication.terminate), keyEquivalent: "q")
        item.menu = m
        item.button?.performClick(nil)
        item.menu = nil
    }

    @objc private func openWelcome() {
        popover.performClose(nil)
        guard welcome == nil else { return front() }
        let w = NSWindow(contentRect: NSRect(x: 0, y: 0, width: 960, height: 600), styleMask: [.titled, .closable, .fullSizeContentView], backing: .buffered, defer: false)
        w.title = "Welcome to Twining"
        w.titleVisibility = .hidden
        w.titlebarAppearsTransparent = true
        w.isMovableByWindowBackground = true
        w.isReleasedWhenClosed = false
        w.delegate = self
        let s = Show(model: model)
        show = s
        let host = NSHostingView(rootView: Welcome(model: model, show: s) { [weak self] in self?.finishWelcome() })
        host.safeAreaRegions = []
        w.contentView = host
        w.center()
        welcome = w
        front()
    }

    private func front() {
        NSApp.activate(ignoringOtherApps: true)
        welcome?.makeKeyAndOrderFront(nil)
    }

    func finishWelcome() {
        NSAnimationContext.runAnimationGroup({ c in
            c.duration = 0.3
            welcome?.animator().alphaValue = 0
        }, completionHandler: { MainActor.assumeIsolated { self.welcome?.close(); self.open() } })
    }

    func windowWillClose(_ n: Notification) {
        guard let w = welcome, n.object as? NSWindow === w else { return }
        show?.sound.quiet()
        show = nil
        welcome = nil
        w.contentView = nil
        model.welcomed = true
        if !leaving { model.panelClosed() }
        leaving = false
    }

    private func open() {
        if welcome != nil { return front() }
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

    /// The intro can't show the numbers to compare, so it makes way for the panel.
    private func leaveIntro() {
        guard case .compare = model.hub.pairing, welcome != nil, !leaving else { return }
        leaving = true
        finishWelcome()
    }

    /// Pairing brings up system questions, which would otherwise close the panel and stop the pairing.
    private func keepOpen() { popover.behavior = model.page == .add || model.hub.pairing != .idle ? .applicationDefined : .transient }

    private func updateIcon() {
        let hub = model.hub
        item.button?.image = StrandIcon.menuBar
        item.button?.appearsDisabled = hub.link == .searching || hub.paused
        let there = hub.devices.filter(\.connected).map(\.name)
        let s = switch hub.link { case .unpaired: "not paired"; case .searching: "looking for \(hub.devices.count == 1 ? hub.devices[0].name : "your devices")"; case .connected: hub.paused ? "paused" : "connected to \(there.formatted())" }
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
