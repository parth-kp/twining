import Foundation

/// The newest copy known here, wherever it was made. Decides what is worth using and passing on.
struct Newest {
    static let lifetime: TimeInterval = 600

    private(set) var id = ""
    private(set) var at = -TimeInterval.infinity
    private(set) var clip: Hub.Clip?
    private var seen: [String] = []

    /// Something was copied here. Without a clip it still counts as newer than anything on its way.
    mutating func made(_ clip: Hub.Clip?, at t: TimeInterval = Clock.now) {
        set(UUID().uuidString, t, clip)
    }

    mutating func arrived(_ newID: String, _ clip: Hub.Clip, at t: TimeInterval) -> Bool {
        guard !seen.contains(newID) else { return false }
        remember(newID)
        guard t >= at - 1 else { return false }
        set(newID, max(t, at), clip)
        return true
    }

    mutating func drop() { clip = nil }

    func live(now: TimeInterval = Clock.now) -> Hub.Clip? { now - at < Self.lifetime ? clip : nil }

    private mutating func set(_ newID: String, _ t: TimeInterval, _ c: Hub.Clip?) {
        (id, at, clip) = (newID, t, c)
        remember(newID)
    }

    private mutating func remember(_ s: String) {
        guard !seen.contains(s) else { return }
        seen.append(s)
        if seen.count > 256 { seen.removeFirst() }
    }
}
