import Foundation
import Network

/// Finds other computers running Twining.
@MainActor
final class Nearby {
    nonisolated static let type = "_twining._tcp"

    struct Found: Equatable { let id: String?, name: String, endpoint: NWEndpoint }

    private(set) var found: [Found] = []
    var onChange: () -> Void = {}
    /// The computers worth asking whether they're still there. Nil while nobody looks at the list.
    var candidates: () -> [Found]? = { nil }
    private var browser: NWBrowser?
    private var missed: [NWEndpoint: Int] = [:]
    private var asking: Set<NWEndpoint> = []
    private var rounds: Task<Void, Never>?

    var isOn: Bool {
        get { browser != nil }
        set {
            guard newValue != isOn else { return }
            guard newValue else {
                browser?.cancel()
                browser = nil
                found = []
                watch()
                return
            }
            let b = NWBrowser(for: .bonjourWithTXTRecord(type: Self.type, domain: nil), using: .tcp)
            b.browseResultsChangedHandler = { [weak self, weak b] results, _ in
                MainActor.assumeIsolated {
                    guard let self, let b, b === self.browser else { return }
                    self.found = results.compactMap { r in
                        guard case .service(let name, _, _, _) = r.endpoint else { return nil }
                        var id: String?
                        if case .bonjour(let txt) = r.metadata { id = txt["id"] }
                        return Found(id: id, name: name, endpoint: r.endpoint)
                    }
                    self.watch()
                    self.onChange()
                }
            }
            b.stateUpdateHandler = { [weak self, weak b] s in
                guard case .failed = s else { return }
                MainActor.assumeIsolated { if let b, b === self?.browser { self?.isOn = false } }
            }
            browser = b
            b.start(queue: .main)
            watch()
        }
    }

    /// The network remembers a computer for an hour after it crashed or left, so only ones that answer are listed.
    func answers(_ f: Found) -> Bool { missed[f.endpoint].map { $0 < 2 } ?? false }

    /// Call when `candidates` or `found` may have changed.
    func watch() {
        guard isOn, candidates() != nil else {
            rounds?.cancel()
            rounds = nil
            missed = [:]
            return
        }
        ask { missed[$0.endpoint] == nil }
        rounds = rounds ?? Task { [weak self] in
            while (try? await Task.sleep(for: .seconds(3))) != nil { self?.ask { _ in true } }
        }
    }

    private func ask(_ which: (Found) -> Bool) {
        let all = candidates() ?? []
        missed = missed.filter { k, _ in all.contains { $0.endpoint == k } }
        for f in all where which(f) && asking.insert(f.endpoint).inserted {
            Task {
                let there = await Self.reaches(f.endpoint)
                asking.remove(f.endpoint)
                guard rounds != nil, candidates()?.contains(where: { $0.endpoint == f.endpoint }) == true else { return }
                let before = answers(f)
                missed[f.endpoint] = there ? 0 : (missed[f.endpoint] ?? 1) + 1
                if answers(f) != before { onChange() }
            }
        }
    }

    /// Only opens a connection and hangs up, which the other side ignores.
    private static func reaches(_ e: NWEndpoint) async -> Bool {
        let c = FrameConn(NWConnection(to: e, using: ipv4(.init(tls: nil))))
        defer { c.conn.cancel() }
        return (try? await c.start(within: 2.5)) != nil
    }

    /// The Windows app only listens on IPv4.
    static func ipv4(_ p: NWParameters) -> NWParameters {
        (p.defaultProtocolStack.internetProtocol as? NWProtocolIP.Options)?.version = .v4
        return p
    }
}
