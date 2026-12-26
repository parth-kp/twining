import Foundation
import Network

@MainActor
public final class Hub {
    public enum Link: Equatable { case unpaired, searching, connected }

    public struct Item: Equatable {
        public enum Kind: String { case text, image, file }
        public var kind: Kind, name: String, size: Int64, outgoing: Bool, date = Date(), url: URL? = nil
    }

    public struct Moving: Equatable, Identifiable {
        public var id: String, device: String, name: String, done: Int64, total: Int64, outgoing: Bool, rate: Double
    }

    public struct Clip { public let kind: String, mime: String, name: String, data: Data
        public init(kind: String, mime: String, name: String, data: Data) { self.kind = kind; self.mime = mime; self.name = name; self.data = data }
    }

    public struct Device: Identifiable, Equatable {
        public let id: String, name: String, icon: String, connected: Bool, paused: Bool
        /// What it calls itself, when it's called something else here.
        public let ownName: String
    }

    public struct Me: Codable, Equatable { public var name: String?, icon: String? }

    public struct Computer: Identifiable, Equatable {
        public let id: String, name: String
        /// Older versions can only pair with phones.
        public let canPair: Bool
        let endpoint: NWEndpoint
    }

    /// Kept on disk, so nothing is shared by surprise after a restart. Every device is told on connecting.
    public private(set) var paused = false {
        didSet {
            guard paused != oldValue else { return }
            if paused { try? Data().write(to: pauseMark) } else { try? FileManager.default.removeItem(at: pauseMark) }
        }
    }
    public private(set) var last: Item?
    public internal(set) var notice: String?
    public private(set) var port: UInt16?
    public private(set) var pairing = Pairing.idle

    public var isBusy: Bool { lines.contains(where: \.isBusy) }
    public var moving: [Moving] { lines.flatMap(\.moving) }
    public var link: Link { lines.isEmpty ? .unpaired : lines.contains { $0.clip != nil } ? .connected : .searching }
    public var devices: [Device] {
        lines.map { l in
            let p = l.peer
            return Device(id: p.fingerprint, name: p.label ?? p.name, icon: Icon.known(p.picture ?? p.icon) ?? (p.dials ? "laptop" : "phone"), connected: l.clip != nil, paused: l.isPaused, ownName: p.name)
        }
    }
    public var name: String { me.name ?? defaultName }
    public var icon: String { Icon.known(me.icon) ?? defaultIcon }
    public var addresses: [String] { Server.localIPv4() }
    public var nearby: [Computer] {
        strangers.filter(finder.answers)
            .map { Computer(id: $0.id ?? "\($0.endpoint)", name: $0.name, canPair: $0.id != nil, endpoint: $0.endpoint) }
            .sorted { $0.name.localizedStandardCompare($1.name) == .orderedAscending }
    }

    private var strangers: [Nearby.Found] {
        let mine = fingerprint.prefix(16)
        return finder.found.filter { f in f.id.map { id in id != mine && !lines.contains { $0.peer.fingerprint.hasPrefix(id) } } ?? true }
    }

    public var onChange: () -> Void = {}
    public var onClip: (Clip) -> Void = { _ in }
    public var onFiles: ([URL]) -> Void = { _ in }
    public var onResumed: () -> Void = {}
    /// A pairing code was used up, and a new one is needed if it's still on screen.
    public var onCodeUsed: () -> Void = {}

    public var downloads: URL
    private let dir: URL, defaultName: String, defaultIcon: String
    private let identity: Identity, gate: Gate, server: Server, finder = Nearby()
    private var me: Me
    private var lines: [Line] = []
    private(set) var newest = Newest()
    private var reported = ""
    private var attempt: Attempt?
    private var pairingOpen = false

    private var pauseMark: URL { dir.appendingPathComponent("paused") }
    private var peersFile: URL { dir.appendingPathComponent("peers.json") }
    private var fingerprint: String { identity.fingerprint }
    var partials: URL { dir.appendingPathComponent("partial") }

    public init(dir: URL, downloads: URL, name: String, icon: String = "laptop") throws {
        self.dir = dir
        self.downloads = downloads
        defaultName = SafeName.device(name)
        defaultIcon = icon
        identity = try Identity.loadOrCreate(in: dir)
        me = Self.read(dir.appendingPathComponent("me.json")) ?? Me()
        let single = dir.appendingPathComponent("peer.json"), many = dir.appendingPathComponent("peers.json")
        let known: [Peer]
        let moved = !FileManager.default.fileExists(atPath: many.path)
        if moved { known = (Self.read(single) as Peer?).map { [$0] } ?? [] } else { known = Self.read(many) ?? [] }
        gate = Gate(pinned: Set(known.map(\.fingerprint)))
        server = Server(identity: identity, gate: gate, name: me.name ?? defaultName)
        lines = known.map { Line($0, hub: self) }
        paused = !known.isEmpty && FileManager.default.fileExists(atPath: pauseMark.path)
        if moved, !known.isEmpty { save() }
        if FileManager.default.fileExists(atPath: many.path) { try? FileManager.default.removeItem(at: single) }
        server.onPort = { [weak self] p in MainActor.assumeIsolated { self?.portChanged(p) } }
        server.onConnection = { [weak self] c in Task { @MainActor in await self?.accept(c) } }
        finder.candidates = { [weak self] in self.flatMap { $0.pairingOpen ? $0.strangers : nil } }
        finder.onChange = { [weak self] in
            guard let self else { return }
            for l in self.lines where l.clip == nil && !self.endpoints(of: l.peer).isEmpty { l.nudge() }
            self.changed()
        }
    }

    private static func read<T: Decodable>(_ f: URL) -> T? { (try? Data(contentsOf: f)).flatMap { try? JSONDecoder().decode(T.self, from: $0) } }

    /// Also called after sleep, when old connections are often dead.
    public func start(port: UInt16? = nil) {
        // Loose files are from version 1.2, which didn't keep them by device.
        Transfer.sweep(partials)
        server.start(port: port ?? Server.preferredPort)
        for l in lines { l.start(); l.nudge() }
        lookAround()
    }

    func changed() { onChange() }

    func save() { try? writePrivate(JSONEncoder().encode(lines.map(\.peer)), to: peersFile) }

    // MARK: Names

    public func setMe(name: String, icon: String) {
        let n = SafeName.device(name)
        me = Me(name: n.isEmpty || n == defaultName ? nil : n, icon: icon == defaultIcon ? nil : icon)
        try? JSONEncoder().encode(me).write(to: dir.appendingPathComponent("me.json"), options: .atomic)
        server.rename(self.name)
        for l in lines { l.say(greeting("me")) }
        changed()
    }

    public func setDevice(_ id: String, name: String, icon: String) {
        guard let l = line(id) else { return }
        let n = SafeName.device(name)
        l.peer.label = n.isEmpty || n == l.peer.name ? nil : n
        l.peer.picture = icon == Icon.known(l.peer.icon) ? nil : icon
        save()
        changed()
    }

    func greeting(_ type: String) -> Header {
        var h = Header(type)
        h.v = 2
        h.name = name
        h.icon = icon
        return h
    }

    // MARK: Devices

    private func line(_ fp: String) -> Line? { lines.first { $0.peer.fingerprint == fp } }

    private func store(_ p: Peer) -> Line {
        var p = p
        if let old = line(p.fingerprint) {
            (p.label, p.picture) = (old.peer.label, old.peer.picture)
            old.end(saying: false)
            lines.removeAll { $0 === old }
        }
        let l = Line(p, hub: self)
        lines.append(l)
        gate.pin(p.fingerprint)
        save()
        notice = nil
        l.start()
        changed()
        return l
    }

    public func unpair(_ id: String) {
        guard let l = line(id) else { return }
        remove(l, saying: true)
    }

    func remove(_ l: Line, saying goodbye: Bool = false) {
        gate.forget(l.peer.fingerprint)
        lines.removeAll { $0 === l }
        l.end(saying: goodbye)
        save()
        if lines.isEmpty { (paused, last) = (false, nil); newest.drop(); try? FileManager.default.removeItem(at: partials) }
        lookAround()
        changed()
    }

    func denied(_ l: Line) {
        guard lines.contains(where: { $0 === l }) else { return }
        remove(l)
        notice = "\(l.peer.label ?? l.peer.name) no longer recognises this computer. Pair again."
        changed()
    }

    // MARK: Copies

    /// Something was copied here. Goes to every device now, or when it comes back within ten minutes.
    public func publish(_ c: Clip) {
        guard !paused, !lines.isEmpty else { return touch() }
        newest.made(c)
        shared()
    }

    /// Something was copied here that mustn't be sent. An older copy from elsewhere must not replace it.
    public func touch() { newest.made(nil) }

    func arrived(_ id: String, _ c: Clip, at t: TimeInterval) {
        guard !paused, newest.arrived(id, c, at: t) else { return }
        reported = id
        onClip(c)
        moved(Item(kind: .init(rawValue: c.kind) ?? .text, name: c.name, size: Int64(c.data.count), outgoing: false))
        shared()
    }

    private func shared() {
        for l in lines { l.sync() }
        let id = newest.id
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(Newest.lifetime))
            if self?.newest.id == id { self?.newest.drop() }
        }
    }

    func reached(_ id: String, _ c: Clip) {
        guard reported != id else { return }
        reported = id
        notice = nil
        moved(Item(kind: .init(rawValue: c.kind) ?? .text, name: c.name, size: Int64(c.data.count), outgoing: true))
    }

    /// Publishes, then waits to hear whether anything received it.
    @discardableResult
    public func send(_ c: Clip) async -> Bool {
        let targets = lines.filter(\.isReady)
        publish(c)
        guard !paused, !targets.isEmpty else { return false }
        let id = newest.id
        while newest.id == id, targets.contains(where: { $0.clip != nil }) {
            if targets.contains(where: { $0.holds(id) }) { return true }
            try? await Task.sleep(for: .milliseconds(20))
        }
        return targets.contains { $0.holds(id) }
    }

    func moved(_ i: Item) {
        last = i
        changed()
    }

    public func setPaused(_ on: Bool) {
        paused = on
        if on { newest.drop() } else { onResumed() }
        for l in lines { l.pausedHere() }
        changed()
    }

    // MARK: Files

    public func send(files urls: [URL], to ids: some Collection<String>) {
        let targets = lines.filter { ids.contains($0.peer.fingerprint) }
        var skipped = false
        for l in targets {
            // Each device gets its own ids, so cancelling one leaves the others alone.
            let files = urls.compactMap { try? OutFile(url: $0) }
            skipped = skipped || files.count < urls.count
            l.queue(files)
        }
        notice = skipped ? "Folders can't be sent yet. Zip them first." : nil
        changed()
    }

    public func cancelTransfer(_ id: String) { for l in lines { l.cancel(id) } }

    // MARK: Finding computers

    func lookAround() {
        finder.isOn = pairingOpen || lines.contains { $0.peer.dials && $0.clip == nil }
        finder.watch()
    }

    func endpoints(of p: Peer) -> [NWEndpoint] { finder.found.filter { $0.id.map(p.fingerprint.hasPrefix) ?? false }.map(\.endpoint) }

    func connection(to e: NWEndpoint, trusting fp: String?) -> FrameConn {
        FrameConn(NWConnection(to: e, using: Nearby.ipv4(Server.parameters(identity) { fp == nil || $0 == fp })))
    }

    // MARK: Pairing

    /// While open, unknown devices may try to pair, with this code or by comparing numbers.
    public func openPairing() -> String? {
        guard let port else { return nil }
        pairingOpen = true
        lookAround()
        return PairLink.make(hosts: Server.localIPv4(), port: port, fingerprint: fingerprint, secret: gate.openPairing(), name: name)
    }

    public func closePairing() {
        pairingOpen = false
        gate.closePairing()
        end(attempt, .idle)
        pairing = .idle
        lookAround()
    }

    public func pair(with c: Computer) { pair(at: c.endpoint) }

    /// An address someone typed, with or without a port.
    public func pair(address: String) {
        let parts = address.trimmingCharacters(in: .whitespaces).split(separator: ":", maxSplits: 1).map(String.init)
        guard let host = parts.first, let port = parts.count > 1 ? UInt16(parts[1]) : Server.preferredPort, port > 0 else {
            return ended(.failed("Type an address like 192.168.1.20."))
        }
        pair(at: .hostPort(host: .init(host), port: .init(rawValue: port)!))
    }

    private func pair(at e: NWEndpoint) {
        end(attempt, .idle)
        let a = Attempt(connection(to: e, trusting: nil), listening: false)
        attempt = a
        pairing = .connecting
        changed()
        limit(a)
        Task {
            do {
                try await a.conn.start(within: 6)
                guard let fp = a.conn.peerFingerprint else { throw WireError.closed }
                guard fp != fingerprint else { return end(a, .failed("That's this computer.")) }
                a.fingerprint = fp
                var h = greeting("hello")
                h.ch = "pair"
                try await a.conn.send(h)
                let commit = try await a.conn.next().header
                guard commit.t == "commit", let hash = commit.sha256 else { throw WireError.denied }
                let mine = Attempt.nonce()
                var n = Header("nonce")
                n.nonce = mine.hex
                try await a.conn.send(n)
                guard let theirs = try await a.conn.next().header.nonce.flatMap(Data.init(hex:)), theirs.count == 32, sha256Hex(theirs) == hash else { throw WireError.denied }
                compare(a, commit, Attempt.digits(listener: fp, dialer: fingerprint, a: mine, b: theirs))
                guard try await a.conn.next().header.t == "paired", a.agreed, attempt === a else { throw WireError.closed }
                let at = a.conn.remote
                end(a, .idle)
                _ = store(Peer(fingerprint: fp, name: a.name, icon: a.icon, v: 2, hosts: at.map { [$0.host] } ?? [], port: at?.port))
            } catch {
                // If both computers picked each other, the other one's attempt is about to arrive.
                if a.name.isEmpty { try? await Task.sleep(for: .seconds(1.5)) }
                end(a, .failed(a.name.isEmpty ? "Couldn't connect. Open Add a device in Twining on the other computer, then try again." : "\(a.name) didn't confirm. Try again."))
            }
        }
    }

    private func answer(_ c: FrameConn, _ hello: Header, _ fp: String) async throws {
        // We may be picking this same computer right now, and only its certificate will tell.
        for _ in 0..<50 {
            guard let mine = attempt, !mine.listening, mine.fingerprint.isEmpty else { break }
            try await Task.sleep(for: .milliseconds(20))
        }
        if let mine = attempt {
            guard !mine.listening, mine.fingerprint == fp, fp < fingerprint else { return try await c.send(Header("denied")) }
            attempt = nil
            mine.conn.close()
        }
        guard gate.isOpen, fp != fingerprint else { return try await c.send(Header("denied")) }
        let a = Attempt(c, listening: true)
        a.fingerprint = fp
        attempt = a
        limit(a)
        do {
            let mine = Attempt.nonce()
            var h = greeting("commit")
            h.sha256 = sha256Hex(mine)
            try await c.send(h)
            guard let theirs = try await c.next().header.nonce.flatMap(Data.init(hex:)), theirs.count == 32 else { throw WireError.badFrame }
            var n = Header("nonce")
            n.nonce = mine.hex
            try await c.send(n)
            compare(a, hello, Attempt.digits(listener: fingerprint, dialer: fp, a: theirs, b: mine))
            guard try await c.next().header.t == "match" else { throw WireError.badFrame }
            a.matched = true
            settle(a)
            // Stays open until the other side has read our answer.
            _ = try? await c.next()
            if attempt === a { throw WireError.closed }
        } catch {
            end(a, .failed("\(a.name.isEmpty ? "The other computer" : a.name) didn't confirm. Try again."))
        }
    }

    private func compare(_ a: Attempt, _ h: Header, _ digits: String) {
        guard attempt === a else { return }
        a.name = SafeName.device(h.name ?? "Computer")
        a.icon = h.icon
        pairing = .compare(digits: digits, name: a.name)
        changed()
    }

    /// The person at this computer says whether the numbers are the same.
    public func confirm(_ same: Bool) {
        guard let a = attempt, case .compare = pairing else { return }
        guard same else { return end(a, .idle) }
        a.agreed = true
        pairing = .waiting(name: a.name)
        changed()
        if a.listening { settle(a) } else { Task { try? await a.conn.send(Header("match")) } }
    }

    private func settle(_ a: Attempt) {
        guard attempt === a, a.agreed, a.matched else { return }
        attempt = nil
        _ = store(Peer(fingerprint: a.fingerprint, name: a.name, icon: a.icon, v: 2))
        Task { try? await a.conn.send(Header("paired")) }
        ended(.idle)
    }

    private func limit(_ a: Attempt) {
        Task { [weak self] in
            try? await Task.sleep(for: .seconds(Gate.lifetime))
            self?.end(a, .failed("That took too long. Try again."))
        }
    }

    private func end(_ a: Attempt?, _ p: Pairing) {
        guard let a, attempt === a else { return }
        attempt = nil
        a.conn.close()
        ended(p)
    }

    private func ended(_ p: Pairing) {
        pairing = p
        if pairingOpen {
            gate.closePairing()
            onCodeUsed()
        }
        changed()
    }

    // MARK: Connections

    private func portChanged(_ p: UInt16?) {
        port = p
        if p == nil { notice = "Can't open a network port. Quit and reopen Twining." }
        changed()
    }

    private func accept(_ c: FrameConn) async {
        let admitted = Flag()
        Task {
            try? await Task.sleep(for: .seconds(15))
            if !admitted.isSet { c.close() }
        }
        defer {
            admitted.set()
            c.close()
        }
        do {
            try await c.start()
            let hello = try await c.next().header
            guard hello.t == "hello", let fp = c.peerFingerprint else { return }
            if hello.ch == "pair" {
                admitted.set()
                return try await answer(c, hello, fp)
            }
            let verdict = gate.admit(fp, secret: hello.secret)
            guard verdict != .denied else {
                try await c.send(Header("denied"))
                return
            }
            admitted.set()
            let l: Line
            if verdict == .paired {
                l = store(Peer(fingerprint: fp, name: SafeName.device(hello.name ?? "Phone"), icon: hello.icon, v: hello.v))
                onCodeUsed()
            } else {
                guard let known = line(fp), !known.peer.dials else { return }
                l = known
                l.met(hello)
            }
            l.adopt(c)
            defer { l.drop(c) }
            try await c.send(greeting("welcome"))
            if hello.ch == "clip" { try await l.run(c) } else if hello.dir == "down" { await l.collect(c) } else { await l.receive(on: c) }
        } catch {}
    }
}

public enum Icon {
    public static let all = ["laptop", "desktop", "phone", "tablet", "home", "work", "game", "music", "heart", "star", "leaf", "bolt"]
    static func known(_ s: String?) -> String? { s.flatMap { all.contains($0) ? $0 : nil } }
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
