import Foundation

@MainActor
public final class Hub {
    public enum Link: Equatable { case unpaired, searching, connected }

    public struct Item: Equatable {
        public enum Kind: String { case text, image, file }
        public var kind: Kind, name: String, size: Int64, outgoing: Bool, date = Date(), url: URL? = nil
    }

    public struct Moving: Equatable {
        public var id: String, name: String, done: Int64, total: Int64, outgoing: Bool, rate: Double
    }

    public struct Clip { public let kind: String, mime: String, name: String, data: Data
        public init(kind: String, mime: String, name: String, data: Data) { self.kind = kind; self.mime = mime; self.name = name; self.data = data }
    }

    public private(set) var peer: Peer?
    /// Kept on disk, so nothing is shared by surprise after a restart. The phone is told on every connection.
    public private(set) var paused = false {
        didSet {
            guard paused != oldValue else { return }
            if paused { try? Data().write(to: pauseMark) } else { try? FileManager.default.removeItem(at: pauseMark) }
        }
    }
    public var isBusy: Bool { moving != nil || !outbox.isEmpty }
    public private(set) var last: Item?
    public private(set) var moving: Moving?
    public private(set) var notice: String?
    public private(set) var port: UInt16?
    public var link: Link { peer == nil ? .unpaired : clip == nil ? .searching : .connected }

    public var onChange: () -> Void = {}
    public var onClip: (Clip) -> Void = { _ in }
    public var onFiles: ([URL]) -> Void = { _ in }
    public var onConnected: () -> Void = {}
    public var onResumed: () -> Void = {}

    public var downloads: URL
    private let dir: URL, name: String
    private var pauseMark: URL { dir.appendingPathComponent("paused") }
    private let gate: Gate, server: Server
    private let fingerprint: String
    private var clip: FrameConn?
    private var channels: [ObjectIdentifier: FrameConn] = [:]
    private var acks: [String: CheckedContinuation<Bool, Never>] = [:]
    private var outbox: [OutFile] = []
    private var sending = false
    private var movingConn: FrameConn?
    private var cancelled: Set<String> = []
    private var rateMark = (id: "", time: Date(), done: Int64(0))

    public init(dir: URL, downloads: URL, name: String) throws {
        self.dir = dir
        self.downloads = downloads
        self.name = name
        let identity = try Identity.loadOrCreate(in: dir)
        fingerprint = identity.fingerprint
        peer = (try? Data(contentsOf: dir.appendingPathComponent("peer.json"))).flatMap { try? JSONDecoder().decode(Peer.self, from: $0) }
        paused = peer != nil && FileManager.default.fileExists(atPath: dir.appendingPathComponent("paused").path)
        gate = Gate(pinned: peer?.fingerprint)
        server = Server(identity: identity, gate: gate, name: name)
        server.onPort = { [weak self] p in MainActor.assumeIsolated { self?.portChanged(p) } }
        server.onConnection = { [weak self] c in Task { @MainActor in await self?.accept(c) } }
    }

    public func start(port: UInt16? = nil) {
        Transfer.sweep(partials)
        server.start(port: port ?? Server.preferredPort)
    }

    // MARK: Pairing

    public func openPairing() -> String? {
        guard peer == nil, let port else { return nil }
        return PairLink.make(hosts: Server.localIPv4(), port: port, fingerprint: fingerprint, secret: gate.openPairing(), name: name)
    }

    public func closePairing() { gate.closePairing() }

    public func unpair() {
        let old = clip
        Task { try? await old?.send(Header("unpair")); old?.close() }
        forget()
    }

    private func forget() {
        gate.forget()
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("peer.json"))
        try? FileManager.default.removeItem(at: partials)
        for (_, c) in channels where c !== clip { c.close() }
        channels = [:]
        clip = nil
        peer = nil
        last = nil
        outbox = []
        paused = false
        failAcks()
        onChange()
    }

    // MARK: Sending

    public func setPaused(_ on: Bool) {
        paused = on
        if !on { onResumed(); signalFiles() }
        var h = Header("pause")
        h.on = on
        Task { try? await clip?.send(h) }
        onChange()
    }

    @discardableResult
    public func send(_ c: Clip) async -> Bool {
        guard !paused, let conn = clip else { return false }
        let id = UUID().uuidString
        var h = Header("clip", id: id)
        h.kind = c.kind
        h.mime = c.mime
        h.name = c.name
        let seconds = 5 + Double(c.data.count) / 1_000_000
        let ok = await withCheckedContinuation { k in
            acks[id] = k
            Task {
                do { try await conn.send(h, body: c.data) } catch { finishAck(id, false) }
            }
            Task {
                try? await Task.sleep(for: .seconds(seconds))
                finishAck(id, false)
            }
        }
        if ok {
            last = Item(kind: .init(rawValue: c.kind) ?? .text, name: c.name, size: Int64(c.data.count), outgoing: true)
            notice = nil
            onChange()
        } else if clip === conn {
            conn.close()
        }
        return ok
    }

    public func send(files urls: [URL]) {
        let files = urls.compactMap { try? OutFile(url: $0) }
        if files.count < urls.count { notice = "Folders can't be sent yet. Zip them first." } else { notice = nil }
        outbox += files
        signalFiles()
        onChange()
    }

    public func cancelTransfer() {
        guard let m = moving else { return }
        if m.outgoing { outbox.removeAll { $0.id == m.id } }
        let c = movingConn
        cancelled.insert(m.id)
        Task {
            try? await c?.send(Header("cancel", id: m.id))
            // Closing with unread data resets the connection, which can destroy the cancel in flight.
            try? await Task.sleep(for: .milliseconds(500))
            c?.close()
        }
        if !m.outgoing { try? FileManager.default.removeItem(at: partials.appendingPathComponent("\(m.id).part")) }
        moving = nil
        onChange()
    }

    private func signalFiles() {
        guard !outbox.isEmpty, !sending, !paused, let clip else { return }
        Task { try? await clip.send(Header("files")) }
    }

    // MARK: Connections

    private var partials: URL { dir.appendingPathComponent("partial") }

    private func portChanged(_ p: UInt16?) {
        port = p
        if p == nil { notice = "Can't open a network port. Quit and reopen Twining." }
        onChange()
    }

    private func accept(_ c: FrameConn) async {
        let key = ObjectIdentifier(c)
        let admitted = Flag()
        Task {
            try? await Task.sleep(for: .seconds(15))
            if !admitted.isSet { c.close() }
        }
        defer {
            admitted.set()
            c.close()
            channels[key] = nil
        }
        do {
            try await c.start()
            let hello = try await c.next().header
            guard hello.t == "hello", let fp = c.peerFingerprint else { return }
            let verdict = gate.admit(fp, secret: hello.secret)
            guard verdict != .denied else {
                try await c.send(Header("denied"))
                return
            }
            admitted.set()
            if verdict == .paired || peer?.name != hello.name { remember(Peer(fingerprint: fp, name: hello.name ?? "Phone")) }
            channels[key] = c
            var welcome = Header("welcome")
            welcome.name = name
            try await c.send(welcome)
            if hello.ch == "clip" { try await runClip(c) } else if hello.dir == "down" { await sendOutbox(c) } else { await receiveFiles(c) }
        } catch {}
    }

    private func remember(_ p: Peer) {
        peer = p
        try? writePrivate(JSONEncoder().encode(p), to: dir.appendingPathComponent("peer.json"))
        onChange()
    }

    private func runClip(_ c: FrameConn) async throws {
        Transfer.sweep(partials)
        clip?.close()
        clip = c
        defer {
            if clip === c {
                clip = nil
                failAcks()
                onChange()
            }
        }
        var p = Header("pause")
        p.on = paused
        try await c.send(p)
        onChange()
        onConnected()
        signalFiles()
        while true {
            let f = try await c.next()
            switch f.header.t {
            case "clip":
                guard let id = f.header.id, let kind = Item.Kind(rawValue: f.header.kind ?? ""), kind != .file else { throw WireError.badFrame }
                let name = kind == .text ? "Text" : SafeName.clean(f.header.name ?? "Image")
                onClip(Clip(kind: kind.rawValue, mime: f.header.mime ?? "", name: name, data: f.body))
                last = Item(kind: kind, name: name, size: Int64(f.body.count), outgoing: false)
                onChange()
                try await c.send(Header("ack", id: id))
            case "ack": if let id = f.header.id { finishAck(id, true) }
            case "pause":
                paused = f.header.on ?? false
                if !paused { onResumed(); signalFiles() }
                onChange()
            case "ping": try await c.send(Header("pong"))
            case "unpair": forget()
            default: break
            }
        }
    }

    private func sendOutbox(_ c: FrameConn) async {
        guard !sending else { return }
        sending = true
        movingConn = c
        var retry = false
        drain: while let f = outbox.first {
            do {
                try await Transfer.send(f, on: c, progress: progress(outgoing: true))
                last = Item(kind: .file, name: f.url.lastPathComponent, size: f.size, outgoing: true)
                outbox.removeAll { $0.id == f.id }
                moving = nil
                onChange()
            } catch WireError.cancelled {
                outbox.removeAll { $0.id == f.id }
                break drain
            } catch let e as WireError where e == .hashMismatch || e == .badFrame {
                outbox.removeAll { $0.id == f.id }
                notice = "\(f.url.lastPathComponent) changed while sending. Try again."
                break drain
            } catch is CocoaError {
                outbox.removeAll { $0.id == f.id }
                notice = "Can't read \(f.url.lastPathComponent)."
                break drain
            } catch {
                retry = outbox.contains { $0.id == f.id }
                break drain
            }
        }
        if outbox.isEmpty { try? await c.send(Header("bye")) }
        c.close()
        sending = false
        movingConn = nil
        moving = nil
        onChange()
        if retry { try? await Task.sleep(for: .seconds(2)) }
        signalFiles()
    }

    private func receiveFiles(_ c: FrameConn) async {
        movingConn = c
        var got: [URL] = []
        do {
            while let url = try await Transfer.receive(on: c, into: downloads, partials: partials, progress: progress(outgoing: false)) {
                got.append(url)
                let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                last = Item(kind: .file, name: url.lastPathComponent, size: Int64(size), outgoing: false, url: url)
                moving = nil
                onChange()
            }
        } catch WireError.hashMismatch {
            notice = "A file arrived damaged and was discarded. Send it again."
        } catch let e as CocoaError where cancelled.isEmpty || e.code != .fileNoSuchFile {
            notice = "Can't save to \(downloads.lastPathComponent). Check free space, or choose another folder in Settings."
        } catch {}
        if movingConn === c { movingConn = nil; moving = nil }
        if !got.isEmpty { onFiles(got) }
        onChange()
    }

    private func progress(outgoing: Bool) -> Progress {
        let gateTime = Throttle(0.1)
        return { id, name, done, total in
            guard done == total || gateTime.pass() else { return }
            Task { @MainActor [weak self] in self?.progressed(id, name, done, total, outgoing) }
        }
    }

    private func progressed(_ id: String, _ name: String, _ done: Int64, _ total: Int64, _ outgoing: Bool) {
        guard movingConn != nil, !cancelled.contains(id), done < total, moving?.id != id || moving!.done <= done else { return }
        let now = Date()
        var rate = moving?.id == id ? moving!.rate : 0
        if rateMark.id != id { rateMark = (id, now, done) } else if now.timeIntervalSince(rateMark.time) > 0.5 {
            rate = Double(done - rateMark.done) / now.timeIntervalSince(rateMark.time)
            rateMark = (id, now, done)
        }
        moving = Moving(id: id, name: name, done: done, total: total, outgoing: outgoing, rate: rate)
        onChange()
    }

    private func finishAck(_ id: String, _ ok: Bool) { acks.removeValue(forKey: id)?.resume(returning: ok) }
    private func failAcks() { for id in Array(acks.keys) { finishAck(id, false) } }
}

final class Throttle: @unchecked Sendable {
    private let lock = NSLock(), gap: TimeInterval
    private var at = Date.distantPast
    init(_ gap: TimeInterval) { self.gap = gap }
    func pass() -> Bool {
        lock.withLock {
            let now = Date()
            guard now.timeIntervalSince(at) >= gap else { return false }
            at = now
            return true
        }
    }
}
