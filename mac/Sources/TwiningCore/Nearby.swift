import Foundation
import Network

/// Finds other computers running Twining.
@MainActor
final class Nearby {
    nonisolated static let type = "_twining._tcp"

    struct Found: Equatable { let id: String?, name: String, endpoint: NWEndpoint }

    private(set) var found: [Found] = []
    var onChange: () -> Void = {}
    private var browser: NWBrowser?

    var isOn: Bool {
        get { browser != nil }
        set {
            guard newValue != isOn else { return }
            guard newValue else {
                browser?.cancel()
                browser = nil
                found = []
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
                    self.onChange()
                }
            }
            b.stateUpdateHandler = { [weak self, weak b] s in
                guard case .failed = s else { return }
                MainActor.assumeIsolated { if let b, b === self?.browser { self?.isOn = false } }
            }
            browser = b
            b.start(queue: .main)
        }
    }
}
