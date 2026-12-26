import CryptoKit
import Foundation

public struct OutFile: Sendable, Equatable {
    public let id: String, url: URL, size: Int64
    public init(url: URL) throws {
        let v = try url.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        guard v.isRegularFile == true, let s = v.fileSize else { throw WireError.notAFile }
        id = UUID().uuidString
        self.url = url
        size = Int64(s)
    }
}

public typealias Progress = @Sendable (_ id: String, _ name: String, _ done: Int64, _ total: Int64) -> Void

enum Transfer {
    static let chunk = 256 << 10

    static func send(_ f: OutFile, on c: FrameConn, progress: Progress) async throws {
        let file = try FileHandle(forReadingFrom: f.url)
        defer { try? file.close() }
        var offer = Header("offer", id: f.id)
        offer.name = f.url.lastPathComponent
        offer.total = f.size
        try await c.send(offer)
        let accept = try await reply("accept", id: f.id, on: c)
        guard let offset = accept.offset, (0...f.size).contains(offset) else { throw WireError.badFrame }

        // Reads concurrently with sending so a cancel from the other side stops us mid-file.
        let done = Task { try await reply("done", id: f.id, on: c) }
        defer { done.cancel() }
        let peerStopped = Flag()
        Task { if case .failure = await done.result { peerStopped.set() } }

        do { try await stream(f, file, from: offset, on: c, stopped: peerStopped, progress: progress) } catch {
            // A cancel makes the phone hang up, so our write can fail before we have read why.
            let local = error is CocoaError || error as? WireError == .hashMismatch
            if !local, case .failure(WireError.cancelled) = await done.result { throw WireError.cancelled }
            throw error
        }
        guard try await done.value.ok == true else { throw WireError.hashMismatch }
    }

    private static func stream(_ f: OutFile, _ file: FileHandle, from offset: Int64, on c: FrameConn, stopped: Flag, progress: Progress) async throws {
        var hash = SHA256(), at: Int64 = 0
        while at < f.size {
            guard !stopped.isSet else { throw WireError.closed }
            let limit = at < offset ? min(Int64(chunk), offset - at) : Int64(chunk)
            guard let d = try file.read(upToCount: Int(min(limit, f.size - at))), !d.isEmpty else { throw WireError.hashMismatch }
            hash.update(data: d)
            if at >= offset { try await c.send(Header("chunk", id: f.id), body: d) }
            at += Int64(d.count)
            progress(f.id, f.url.lastPathComponent, at, f.size)
        }
        var end = Header("end", id: f.id)
        end.sha256 = hash.finalize().map { String(format: "%02x", $0) }.joined()
        try await c.send(end)
    }

    /// Returns nil when the sender says bye.
    /// Half-received files are kept so they can resume. After a day the sender isn't coming back for them.
    static func sweep(_ partials: URL) {
        let fm = FileManager.default
        for f in (try? fm.contentsOfDirectory(at: partials, includingPropertiesForKeys: [.contentModificationDateKey])) ?? [] {
            let at = (try? f.resourceValues(forKeys: [.contentModificationDateKey]))?.contentModificationDate
            if f.pathExtension == "part", let at, at < Date().addingTimeInterval(-86_400) { try? fm.removeItem(at: f) }
        }
    }

    static func receive(on c: FrameConn, into dir: URL, partials: URL, progress: Progress) async throws -> URL? {
        let offer = try await c.next().header
        if offer.t == "bye" { return nil }
        guard offer.t == "offer", let id = offer.id, UUID(uuidString: id) != nil, let total = offer.total, total >= 0 else { throw WireError.badFrame }
        let name = SafeName.clean(offer.name ?? "")
        let fm = FileManager.default
        try fm.createDirectory(at: partials, withIntermediateDirectories: true)
        try fm.createDirectory(at: dir, withIntermediateDirectories: true)
        let part = partials.appendingPathComponent("\(id).part")
        if !fm.fileExists(atPath: part.path) { fm.createFile(atPath: part.path, contents: nil) }
        let file = try FileHandle(forUpdating: part)
        defer { try? file.close() }

        var hash = SHA256(), at: Int64 = 0
        while let d = try file.read(upToCount: 1 << 20), !d.isEmpty { hash.update(data: d); at += Int64(d.count) }
        if at > total { try file.truncate(atOffset: 0); hash = SHA256(); at = 0 }

        var accept = Header("accept", id: id)
        accept.offset = at
        try await c.send(accept)
        while true {
            let f = try await c.next()
            guard f.header.id == id else { throw WireError.badFrame }
            switch f.header.t {
            case "chunk":
                at += Int64(f.body.count)
                guard at <= total else { throw WireError.badFrame }
                try file.write(contentsOf: f.body)
                hash.update(data: f.body)
                progress(id, name, at, total)
            case "end":
                let ok = at == total && f.header.sha256 == hash.finalize().map { String(format: "%02x", $0) }.joined()
                var out: URL?
                if ok {
                    out = SafeName.free(name, in: dir)
                    try fm.moveItem(at: part, to: out!)
                } else {
                    try? fm.removeItem(at: part)
                }
                var done = Header("done", id: id)
                done.ok = ok
                try await c.send(done)
                guard let out else { throw WireError.hashMismatch }
                return out
            case "cancel":
                try? fm.removeItem(at: part)
                throw WireError.cancelled
            default: throw WireError.badFrame
            }
        }
    }

    private static func reply(_ type: String, id: String, on c: FrameConn) async throws -> Header {
        let h = try await c.next().header
        if h.t == "cancel" { throw WireError.cancelled }
        guard h.t == type, h.id == id else { throw WireError.badFrame }
        return h
    }
}

final class Flag: @unchecked Sendable {
    private let lock = NSLock()
    private var v = false
    var isSet: Bool { lock.withLock { v } }
    func set() { lock.withLock { v = true } }
}
