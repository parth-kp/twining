import Foundation
import Network

/// Everything about one paired device. Lines never wait for each other.
@MainActor
final class Line {
    private static let waits: [Double] = [1, 2, 5, 10, 30]

    var peer: Peer
    private unowned let hub: Hub
    private(set) var clip: FrameConn?
    private(set) var peerPaused = false
    /// Version 2 devices say whether they are paused before anything is sent to them.
    private var heard = false
    private var since: TimeInterval = 0
    /// The last copy it sent us or acknowledged.
    private var has = ""
    private var syncing = false
    private var channels: [ObjectIdentifier: FrameConn] = [:]
    private var acks: [String: CheckedContinuation<Bool, Never>] = [:]
    private(set) var outbox: [OutFile] = []
    private var sending = false
    private var active: [ObjectIdentifier: (conn: FrameConn, moving: Hub.Moving?)] = [:]
    private var cancelled: Set<String> = []
    private var marks: [String: (time: Date, done: Int64)] = [:]
    private var loop: Task<Void, Never>?
    private var nap: CheckedContinuation<Void, Never>?
    private var gone = false

    init(_ peer: Peer, hub: Hub) {
        self.peer = peer
        self.hub = hub
        peerPaused = peer.paused ?? false
    }

    var isPaused: Bool { peerPaused }
    var isReady: Bool { clip != nil && !peerPaused }
    var moving: [Hub.Moving] { active.values.compactMap(\.moving) }
    var isBusy: Bool { !moving.isEmpty || !outbox.isEmpty }
    private var old: Bool { (peer.v ?? 1) < 2 }
    private var partials: URL { hub.partials.appendingPathComponent(String(peer.fingerprint.prefix(16))) }

    // MARK: Connecting to it

    func start() {
        guard peer.dials, loop == nil else { return }
        loop = Task { [weak self] in
            var fails = 0
            while let self, !self.gone {
                do {
                    let c = try await self.dial("clip")
                    fails = 0
                    try await self.run(c)
                } catch WireError.denied {
                    self.hub.denied(self)
                    return
                } catch {}
                if self.gone { return }
                self.hub.lookAround()
                await self.rest(Self.waits[min(fails, Self.waits.count - 1)])
                fails += 1
            }
        }
    }

    /// Something changed, so try again now, or check a link that may have died in its sleep.
    func nudge() {
        if let c = clip, peer.dials {
            Task { if !(await expect("ping", within: 4, { try await c.send(Header("ping")) })) { c.close() } }
        } else {
            nap?.resume()
            nap = nil
        }
    }

    private func rest(_ seconds: Double) async {
        await withCheckedContinuation { k in
            nap = k
            Task { [weak self] in
                try? await Task.sleep(for: .seconds(seconds))
                self?.nap?.resume()
                self?.nap = nil
            }
        }
    }

    private func dial(_ channel: String, _ dir: String? = nil) async throws -> FrameConn {
        let port = NWEndpoint.Port(rawValue: peer.port ?? Server.preferredPort) ?? .any
        let known = (peer.hosts ?? []).map { NWEndpoint.hostPort(host: .init($0), port: port) }
        for e in hub.endpoints(of: peer) + known where !gone {
            let c = hub.connection(to: e, trusting: peer.fingerprint)
            do {
                try await c.start(within: 4)
                guard c.peerFingerprint == peer.fingerprint else { throw WireError.badFrame }
                var h = hub.greeting("hello")
                h.ch = channel
                h.dir = dir
                try await c.send(h)
                let limit = Task { try await Task.sleep(for: .seconds(10)); c.close() }
                defer { limit.cancel() }
                let reply = try await c.next().header
                guard reply.t == "welcome" else {
                    if reply.t == "denied" { throw WireError.denied }
                    throw WireError.badFrame
                }
                guard !gone else { throw WireError.closed }
                channels[ObjectIdentifier(c)] = c
                met(reply, at: c.remote)
                return c
            } catch WireError.denied {
                c.close()
                throw WireError.denied
            } catch { c.close() }
        }
        throw WireError.closed
    }

    /// Remembers what it calls itself and where it was found.
    func met(_ h: Header, at place: (host: String, port: UInt16)? = nil) {
        var p = peer
        p.v = h.v ?? 1
        p.name = h.name.map(SafeName.device) ?? p.name
        p.icon = h.icon
        if p.dials, let place {
            p.hosts = Array(([place.host] + (p.hosts ?? []).filter { $0 != place.host }).prefix(4))
            p.port = place.port
        }
        guard p != peer else { return }
        peer = p
        hub.save()
    }

    // MARK: Connected

    func adopt(_ c: FrameConn) { channels[ObjectIdentifier(c)] = c }

    func drop(_ c: FrameConn) {
        c.close()
        channels[ObjectIdentifier(c)] = nil
    }

    func run(_ c: FrameConn) async throws {
        Transfer.sweep(hub.partials)
        Transfer.sweep(partials)
        clip?.close()
        clip = c
        since = Clock.now
        if !old || peer.dials { peerPaused = false }
        heard = old && !peer.dials
        defer {
            drop(c)
            if clip === c {
                clip = nil
                failAcks()
                hub.changed()
            }
        }
        if !(old && peer.dials) || hub.paused { try await sayPaused(on: c) }
        hub.changed()
        hub.lookAround()
        ready()
        while true {
            let f = try await c.next()
            switch f.header.t {
            case "clip": try await took(f, from: c)
            case "ack": if let id = f.header.id { finishAck(id, true) }
            case "pong": finishAck("ping", true)
            case "pause": try await pauseChanged(f.header.on ?? false, on: c)
            case "ping": try await c.send(Header("pong"))
            case "files": if peer.dials { fetch() }
            case "me":
                var h = f.header
                h.v = peer.v
                met(h)
                hub.changed()
            case "unpair": hub.remove(self)
            default: break
            }
        }
    }

    private func sayPaused(on c: FrameConn) async throws {
        var p = Header("pause")
        p.on = hub.paused || (old && !peer.dials && peerPaused)
        try await c.send(p)
    }

    private func pauseChanged(_ on: Bool, on c: FrameConn) async throws {
        heard = true
        if on != peerPaused {
            peerPaused = on
            if old, !peer.dials {
                peer.paused = on ? true : nil
                hub.save()
            }
            hub.changed()
        }
        if old, !peer.dials, !on, hub.paused { try await sayPaused(on: c) }
        if !on { ready() }
    }

    /// We paused or resumed.
    func pausedHere() {
        if old, peer.dials { peerPaused = hub.paused }
        guard let c = clip else { return }
        Task { try? await sayPaused(on: c); ready() }
    }

    func say(_ h: Header) {
        guard let c = clip else { return }
        Task { try? await c.send(h) }
    }

    private func ready() {
        sync()
        moveFiles()
    }

    // MARK: Copies

    private func took(_ f: Frame, from c: FrameConn) async throws {
        guard let id = f.header.id, let kind = Hub.Item.Kind(rawValue: f.header.kind ?? ""), kind != .file else { throw WireError.badFrame }
        try await c.send(Header("ack", id: id))
        has = id
        // A version 1 computer catches up without saying how old the copy is.
        let missing: Int64 = old && peer.dials && f.at - since < 3 ? 600_000 : 0
        let age = min(max(f.header.age ?? missing, 0), 86_400_000)
        let name = kind == .text ? "Text" : SafeName.clean(f.header.name ?? "Image")
        hub.arrived(id, Hub.Clip(kind: kind.rawValue, mime: f.header.mime ?? "", name: name, data: f.body), at: f.at - Double(age) / 1000)
    }

    func sync() {
        guard !syncing, heard, !hub.paused, !peerPaused, let c = clip, let copy = hub.newest.live(), hub.newest.id != has else { return }
        syncing = true
        let id = hub.newest.id, at = hub.newest.at
        Task {
            var h = Header("clip", id: id)
            h.kind = copy.kind
            h.mime = copy.mime
            h.name = copy.name
            let ok = await expect(id, within: 5 + Double(copy.data.count) / 1_000_000) {
                h.age = Int64(max(0, Clock.now - at) * 1000)
                try await c.send(h, body: copy.data)
            }
            syncing = false
            if ok {
                has = id
                hub.reached(id, copy)
            } else { drop(c) }
            sync()
        }
    }

    func holds(_ id: String) -> Bool { has == id }

    private func expect(_ id: String, within seconds: Double, _ send: @escaping () async throws -> Void) async -> Bool {
        finishAck(id, false)
        return await withCheckedContinuation { k in
            acks[id] = k
            Task { do { try await send() } catch { finishAck(id, false) } }
            Task {
                try? await Task.sleep(for: .seconds(seconds))
                finishAck(id, false)
            }
        }
    }

    private func finishAck(_ id: String, _ ok: Bool) { acks.removeValue(forKey: id)?.resume(returning: ok) }
    private func failAcks() { for id in Array(acks.keys) { finishAck(id, false) } }

    // MARK: Files

    func queue(_ files: [OutFile]) {
        outbox += files
        moveFiles()
    }

    private func moveFiles() {
        guard !outbox.isEmpty, !sending, !hub.paused, !peerPaused, clip != nil else { return }
        guard peer.dials else { return say(Header("files")) }
        sending = true
        Task {
            if let up = try? await dial("file", "up") { await send(on: up) } else { await rested(retry: true) }
        }
    }

    private func fetch() {
        Task { if let c = try? await dial("file", "down") { await receive(on: c); drop(c) } }
    }

    /// It opened a connection to collect what we have for it.
    func collect(_ c: FrameConn) async {
        guard !sending else { return }
        sending = true
        await send(on: c)
    }

    private func send(on c: FrameConn) async {
        let key = ObjectIdentifier(c)
        active[key] = (c, nil)
        var retry = false
        drain: while let f = outbox.first {
            var failed = true
            do {
                try await Transfer.send(f, on: c, progress: progress(key, outgoing: true))
                hub.moved(.init(kind: .file, name: f.url.lastPathComponent, size: f.size, outgoing: true))
                failed = false
            } catch WireError.cancelled {
            } catch let e as WireError where e == .hashMismatch || e == .badFrame {
                hub.notice = "\(f.url.lastPathComponent) changed while sending. Try again."
            } catch is CocoaError {
                hub.notice = "Can't read \(f.url.lastPathComponent)."
            } catch {
                retry = outbox.contains { $0.id == f.id }
                break drain
            }
            outbox.removeAll { $0.id == f.id }
            active[key]?.moving = nil
            hub.changed()
            if failed { break }
        }
        if outbox.isEmpty { try? await c.send(Header("bye")) }
        drop(c)
        active[key] = nil
        await rested(retry: retry)
    }

    private func rested(retry: Bool) async {
        hub.changed()
        if retry { try? await Task.sleep(for: .seconds(2)) }
        sending = false
        moveFiles()
    }

    func receive(on c: FrameConn) async {
        let key = ObjectIdentifier(c)
        active[key] = (c, nil)
        var got: [URL] = []
        do {
            while let url = try await Transfer.receive(on: c, into: hub.downloads, partials: partials, progress: progress(key, outgoing: false)) {
                got.append(url)
                let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
                active[key]?.moving = nil
                hub.moved(.init(kind: .file, name: url.lastPathComponent, size: Int64(size), outgoing: false, url: url))
            }
        } catch WireError.hashMismatch {
            hub.notice = "A file arrived damaged and was discarded. Send it again."
        } catch let e as CocoaError where !gone && (cancelled.isEmpty || e.code != .fileNoSuchFile) {
            hub.notice = "Can't save to \(hub.downloads.lastPathComponent). Check free space, or choose another folder in Settings."
        } catch {}
        active[key] = nil
        if !got.isEmpty { hub.onFiles(got) }
        hub.changed()
    }

    func cancel(_ id: String) {
        guard let (key, a) = active.first(where: { $0.value.moving?.id == id }) else { return }
        if a.moving!.outgoing { outbox.removeAll { $0.id == id } }
        cancelled.insert(id)
        Task {
            try? await a.conn.send(Header("cancel", id: id))
            // Closing with unread data resets the connection, which can destroy the cancel in flight.
            try? await Task.sleep(for: .milliseconds(500))
            a.conn.close()
        }
        if !a.moving!.outgoing { try? FileManager.default.removeItem(at: partials.appendingPathComponent("\(id).part")) }
        active[key]?.moving = nil
        hub.changed()
    }

    private func progress(_ key: ObjectIdentifier, outgoing: Bool) -> Progress {
        let gate = Throttle(0.1)
        return { id, name, done, total in
            guard done == total || gate.pass() else { return }
            Task { @MainActor [weak self] in self?.progressed(key, id, name, done, total, outgoing) }
        }
    }

    private func progressed(_ key: ObjectIdentifier, _ id: String, _ name: String, _ done: Int64, _ total: Int64, _ outgoing: Bool) {
        guard let a = active[key], !cancelled.contains(id), done < total, a.moving?.id != id || a.moving!.done <= done else { return }
        let now = Date()
        var rate = a.moving?.id == id ? a.moving!.rate : 0
        if let m = marks[id], a.moving?.id == id {
            if now.timeIntervalSince(m.time) > 0.5 {
                rate = Double(done - m.done) / now.timeIntervalSince(m.time)
                marks[id] = (now, done)
            }
        } else { marks = marks.filter { k, _ in active.values.contains { $0.moving?.id == k } }; marks[id] = (now, done) }
        active[key]?.moving = .init(id: id, device: peer.fingerprint, name: name, done: done, total: total, outgoing: outgoing, rate: rate)
        hub.changed()
    }

    // MARK: Ending

    func end(saying goodbye: Bool) {
        gone = true
        let c = clip
        clip = nil
        for (_, a) in active { a.conn.close() }
        for (_, x) in channels where x !== c { x.close() }
        channels = [:]
        outbox = []
        failAcks()
        nap?.resume()
        nap = nil
        Task {
            if goodbye { try? await c?.send(Header("unpair")) }
            c?.close()
        }
        try? FileManager.default.removeItem(at: partials)
    }
}
