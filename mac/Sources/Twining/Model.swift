import AppKit
import Combine
import ServiceManagement
import TwiningCore
import UniformTypeIdentifiers

@MainActor
final class Model: ObservableObject {
    static let autoLimit: Int64 = 25_000_000

    let hub: Hub
    let updater = Updater()
    @Published var pairCode: String?
    @Published private(set) var large: [URL] = []
    @Published var showSettings = false
    @Published private var prefs: Prefs { didSet { try? JSONEncoder().encode(prefs).write(to: prefsFile, options: .atomic) } }
    var onChange: () -> Void = {}
    var onFolderChosen: () -> Void = {}

    private struct Prefs: Codable { var folder: String?, copyFiles: Bool?, autoUpdate: Bool? }
    private let prefsFile: URL
    private let defaultFolder: URL

    /// TWINING_DIR, TWINING_BOARD and TWINING_NAME let tests run beside a real install without touching its data or clipboard.
    private let board: NSPasteboard
    private var handled: Int
    private let seen: URL
    private var unsentSince: Date?
    private var timer: Timer?
    private var renew: Timer?

    init() throws {
        let vars = ProcessInfo.processInfo.environment
        let env = vars["TWINING_DIR"].map { URL(fileURLWithPath: $0) }
        board = vars["TWINING_BOARD"].map { NSPasteboard(name: .init($0)) } ?? .general
        handled = board.changeCount
        let fm = FileManager.default
        let dir = env ?? fm.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appendingPathComponent("Twining")
        seen = dir.appendingPathComponent("welcomed")
        prefsFile = dir.appendingPathComponent("settings.json")
        let saved = (try? Data(contentsOf: prefsFile)).flatMap { try? JSONDecoder().decode(Prefs.self, from: $0) } ?? Prefs()
        prefs = saved
        defaultFolder = env?.appendingPathComponent("Downloads") ?? fm.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        hub = try Hub(
            dir: dir,
            downloads: saved.folder.map { URL(fileURLWithPath: $0, isDirectory: true) } ?? defaultFolder,
            name: vars["TWINING_NAME"] ?? Host.current().localizedName ?? "Mac"
        )
        updater.auto = saved.autoUpdate ?? true
        hub.onChange = { [weak self] in self?.changed() }
        hub.onClip = { [weak self] in self?.received($0) }
        hub.onFiles = { [weak self] in self?.received($0) }
        hub.onConnected = { [weak self] in self?.flush() }
        hub.onResumed = { [weak self] in self?.skipCurrent() }
    }

    func start() {
        hub.start()
        let t = Timer(timeInterval: 0.5, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.tick() } }
        t.tolerance = 0.25
        RunLoop.main.add(t, forMode: .common)
        timer = t
    }

    private var panelOpen = false

    var welcomed: Bool {
        get { FileManager.default.fileExists(atPath: seen.path) }
        set { newValue ? try? Data().write(to: seen) : try? FileManager.default.removeItem(at: seen) }
    }

    func panelOpened() {
        renew?.invalidate()
        panelOpen = true
        refreshCode()
        renew = Timer.scheduledTimer(withTimeInterval: Gate.lifetime - 5, repeats: true) { [weak self] _ in MainActor.assumeIsolated { self?.refreshCode() } }
    }

    func panelClosed() {
        panelOpen = false
        renew?.invalidate()
        pairCode = nil
        showSettings = false
        hub.closePairing()
    }

    private func refreshCode() { pairCode = panelOpen ? hub.openPairing() : nil }

    private func changed() {
        if panelOpen, hub.link == .unpaired, pairCode == nil { refreshCode() }
        if hub.link != .unpaired { pairCode = nil }
        objectWillChange.send()
        onChange()
    }

    // MARK: Clipboard

    /// changeCount is the only thing read on a timer; contents are touched once per copy.
    private func tick() {
        guard board.changeCount != handled else { return }
        handled = board.changeCount
        large = []
        guard hub.link != .unpaired, !hub.paused else { return }
        unsentSince = Date()
        flush()
    }

    private func skipCurrent() {
        handled = board.changeCount
        unsentSince = nil
    }

    private func flush() {
        guard let since = unsentSince, hub.link == .connected, !hub.paused else { return }
        guard Date().timeIntervalSince(since) < 600 else { unsentSince = nil; return }
        let count = handled
        switch Clipboard.read(board) {
        case .nothing: unsentSince = nil
        case .files(let urls):
            unsentSince = nil
            let total = urls.reduce(Int64(0)) { $0 + Int64((try? $1.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0) }
            if total <= Self.autoLimit { hub.send(files: urls) } else { large = urls }
        case .clip(let c):
            Task {
                if await hub.send(c), handled == count { unsentSince = nil }
            }
        }
    }

    private func received(_ c: Hub.Clip) {
        write { b in
            if c.kind == "text" { b.setString(String(decoding: c.data, as: UTF8.self), forType: .string) } else if let img = NSImage(data: c.data) {
                b.writeObjects([img])
                b.setData(c.data, forType: c.mime == "image/jpeg" ? .init("public.jpeg") : .png)
            }
        }
    }

    private func received(_ files: [URL]) {
        // Bounces the Downloads stack in the Dock, as browsers do.
        for f in files { DistributedNotificationCenter.default().post(name: .init("com.apple.DownloadFileFinished"), object: f.path) }
        guard copiesFiles else { return }
        write { b in
            guard files.count == 1, let item = Clipboard.picture(files[0]) else { b.writeObjects(files as [NSURL]); return }
            b.writeObjects([item])
        }
    }

    private func write(_ f: (NSPasteboard) -> Void) {
        board.clearContents()
        f(board)
        skipCurrent()
    }

    // MARK: Panel actions

    var canDrop: Bool { hub.link == .connected && !hub.paused }

    func drop(_ urls: [URL]) -> Bool {
        guard canDrop, !urls.isEmpty else { return false }
        hub.send(files: urls)
        return true
    }

    func sendLarge() {
        hub.send(files: large)
        large = []
    }

    // MARK: Settings

    var folder: URL { hub.downloads }
    var usesDefaultFolder: Bool { prefs.folder == nil }

    func save(to url: URL?) {
        prefs.folder = url?.path
        hub.downloads = url ?? defaultFolder
    }

    private(set) var choosingFolder = false

    func chooseFolder() {
        choosingFolder = true
        let p = NSOpenPanel()
        p.canChooseFiles = false
        p.canChooseDirectories = true
        p.canCreateDirectories = true
        p.directoryURL = folder
        p.prompt = "Save Here"
        p.message = "Choose where files from your phone are saved."
        NSApp.activate(ignoringOtherApps: true)
        p.begin { [weak self] r in
            MainActor.assumeIsolated {
                self?.choosingFolder = false
                if r == .OK, let u = p.url { self?.save(to: u) }
                self?.showSettings = true
                self?.onFolderChosen()
            }
        }
    }

    var copiesFiles: Bool {
        get { prefs.copyFiles ?? true }
        set { prefs.copyFiles = newValue }
    }

    var updatesItself: Bool {
        get { updater.auto }
        set { prefs.autoUpdate = newValue; updater.auto = newValue }
    }

    var opensAtLogin: Bool {
        get { SMAppService.mainApp.status == .enabled }
        set {
            try? newValue ? SMAppService.mainApp.register() : SMAppService.mainApp.unregister()
            objectWillChange.send()
        }
    }
}

enum Clipboard {
    enum Content { case nothing, clip(Hub.Clip), files([URL]) }

    /// Marks that password managers put on secrets. See nspasteboard.org.
    private static let secret: Set<String> = ["org.nspasteboard.ConcealedType", "org.nspasteboard.TransientType", "com.agilebits.onepassword"]

    /// Files first: a Finder copy also carries the file's name as text and its icon as an image.
    static func read(_ b: NSPasteboard) -> Content {
        let types = b.types ?? []
        guard !types.contains(where: { secret.contains($0.rawValue) }) else { return .nothing }
        if types.contains(.fileURL), let urls = b.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL], !urls.isEmpty {
            let files = urls.filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
            return files.isEmpty ? .nothing : .files(files)
        }
        let png = b.data(forType: .png) ?? b.data(forType: .tiff).flatMap { NSBitmapImageRep(data: $0)?.representation(using: .png, properties: [:]) }
        if let png, png.count <= 64 << 20 { return .clip(.init(kind: "image", mime: "image/png", name: "Image.png", data: png)) }
        if let s = b.string(forType: .string), !s.isEmpty, s.utf8.count <= 64 << 20 {
            return .clip(.init(kind: "text", mime: "text/plain", name: "Text", data: Data(s.utf8)))
        }
        return .nothing
    }

    /// The file and its contents together, so a photo pastes into a chat or document as well as into Finder.
    static func picture(_ url: URL) -> NSPasteboardItem? {
        guard let v = try? url.resourceValues(forKeys: [.contentTypeKey, .fileSizeKey]), let type = v.contentType, type.conforms(to: .image),
              (v.fileSize ?? .max) <= 25_000_000, let data = try? Data(contentsOf: url) else { return nil }
        let item = NSPasteboardItem()
        item.setString(url.absoluteString, forType: .fileURL)
        if type == .png || type == .jpeg { item.setData(data, forType: .init(type.identifier)) } else if let tiff = NSImage(data: data)?.tiffRepresentation { item.setData(tiff, forType: .tiff) }
        return item
    }
}
