import Foundation
import TwiningCore

// Headless Mac side for interop tests: twining-peer <state dir> <downloads dir> [port]
// stdin: text <s> | image <path> | file <path> | fileto <device> <path> | touch | pause | resume | cancel | unpair | unpairone <device>
//        pair | look | pick <name> | dial <host> <port> | yes | no | name <s> | icon <s> | quit
@main
@MainActor
struct PeerTool {
    static func main() throws {
        setvbuf(stdout, nil, _IONBF, 0)
        signal(SIGPIPE, SIG_IGN)
        let args = CommandLine.arguments
        let hub = try Hub(dir: URL(fileURLWithPath: args[1]), downloads: URL(fileURLWithPath: args[2]), name: ProcessInfo.processInfo.environment["TWINING_NAME"] ?? "Test Mac")
        var said = "", listed = "", near = "", shown = Pairing.idle
        var announced = false
        @MainActor func pair() { print("QR", hub.openPairing() ?? "none") }
        hub.onChange = {
            let s = "STATE \(hub.link) paused=\(hub.paused) last=\(hub.last.map { "\($0.name):\($0.size):\($0.outgoing ? "out" : "in")" } ?? "-")"
            if s != said { said = s; print(s) }
            let d = hub.devices.map { "\($0.name)=\($0.connected ? "connected" : "searching")\($0.paused ? ":paused" : "")" }.sorted().joined(separator: ",")
            if d != listed { listed = d; print("DEVICES", d) }
            let n = hub.nearby.filter(\.canPair).map(\.name).joined(separator: ",")
            if n != near { near = n; print("NEARBY", n) }
            if hub.pairing != shown {
                shown = hub.pairing
                if case .compare(let n, _) = shown { print("DIGITS", n) }
                if case .failed(let why) = shown { print("PAIRFAIL", why) }
            }
            if hub.port != nil, !announced { announced = true; print("PORT", hub.port!); if hub.devices.isEmpty { pair() } }
        }
        hub.onClip = { print("CLIP", $0.kind, $0.data.count, $0.kind == "text" ? String(decoding: $0.data, as: UTF8.self) : sha256Hex($0.data)) }
        hub.onFiles = { for u in $0 { print("FILE", u.path) } }
        hub.start(port: args.count > 3 ? UInt16(args[3]) : 0)
        @MainActor func id(_ name: String) -> [String] { hub.devices.filter { $0.name == name }.map(\.id) }
        Thread.detachNewThread { @Sendable in
            while let line = readLine() {
                let p = line.split(separator: " ", maxSplits: 1).map(String.init)
                DispatchQueue.main.async {
                    MainActor.assumeIsolated {
                        switch p.first {
                        case "text": Task { print("SENT", await hub.send(.init(kind: "text", mime: "text/plain", name: "Text", data: Data(p[1].utf8)))) }
                        case "image": Task { print("SENT", await hub.send(.init(kind: "image", mime: "image/png", name: "Image.png", data: try! Data(contentsOf: URL(fileURLWithPath: p[1]))))) }
                        case "file": hub.send(files: [URL(fileURLWithPath: p[1])], to: hub.devices.map(\.id))
                        case "fileto":
                            // Device names in tests have no "/" and paths start with one.
                            let cut = p[1].range(of: " /")!
                            hub.send(files: [URL(fileURLWithPath: "/" + p[1][cut.upperBound...])], to: id(String(p[1][..<cut.lowerBound])))
                        case "touch": hub.touch()
                        case "pause": hub.setPaused(true)
                        case "resume": hub.setPaused(false)
                        case "cancel": for m in hub.moving { hub.cancelTransfer(m.id) }
                        case "unpair": for d in hub.devices { hub.unpair(d.id) }
                        case "unpairone": for d in id(p[1]) { hub.unpair(d) }
                        case "pair": pair()
                        case "look": break // Showing the code already looks around.
                        case "pick": if let c = hub.nearby.first(where: { $0.name == p[1] }) { hub.pair(with: c) }
                        case "dial": hub.pair(address: p[1].replacingOccurrences(of: " ", with: ":"))
                        case "yes": hub.confirm(true)
                        case "no": hub.confirm(false)
                        case "name": hub.setMe(name: p[1], icon: hub.icon)
                        case "icon": hub.setMe(name: hub.name, icon: p[1])
                        case "quit": exit(0)
                        default: break
                        }
                    }
                }
            }
            exit(0)
        }
        RunLoop.main.run()
    }
}
