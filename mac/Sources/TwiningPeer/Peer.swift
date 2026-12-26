import Foundation
import TwiningCore

// Headless Mac side for interop tests: twining-peer <state dir> <downloads dir> [port]
// stdin: text <s> | image <path> | file <path> | pause | resume | cancel | unpair | pair | quit
@main
@MainActor
struct PeerTool {
    static func main() throws {
        setvbuf(stdout, nil, _IONBF, 0)
        signal(SIGPIPE, SIG_IGN)
        let args = CommandLine.arguments
        let hub = try Hub(dir: URL(fileURLWithPath: args[1]), downloads: URL(fileURLWithPath: args[2]), name: "Test Mac")
        var said = ""
        var announced = false
        @MainActor func pair() { print("QR", hub.openPairing() ?? "none") }
        hub.onChange = {
            let s = "STATE \(hub.link) paused=\(hub.paused) last=\(hub.last.map { "\($0.name):\($0.size):\($0.outgoing ? "out" : "in")" } ?? "-")"
            if s != said { said = s; print(s) }
            if hub.port != nil, !announced { announced = true; print("PORT", hub.port!); if hub.peer == nil { pair() } }
        }
        hub.onClip = { print("CLIP", $0.kind, $0.data.count, $0.kind == "text" ? String(decoding: $0.data, as: UTF8.self) : sha256Hex($0.data)) }
        hub.onFiles = { for u in $0 { print("FILE", u.path) } }
        hub.start(port: args.count > 3 ? UInt16(args[3]) : 0)
        Thread.detachNewThread { @Sendable in
            while let line = readLine() {
                let p = line.split(separator: " ", maxSplits: 1).map(String.init)
                DispatchQueue.main.async {
                    MainActor.assumeIsolated {
                        switch p.first {
                        case "text": Task { print("SENT", await hub.send(.init(kind: "text", mime: "text/plain", name: "Text", data: Data(p[1].utf8)))) }
                        case "image": Task { print("SENT", await hub.send(.init(kind: "image", mime: "image/png", name: "Image.png", data: try! Data(contentsOf: URL(fileURLWithPath: p[1]))))) }
                        case "file": hub.send(files: [URL(fileURLWithPath: p[1])])
                        case "pause": hub.setPaused(true)
                        case "resume": hub.setPaused(false)
                        case "cancel": hub.cancelTransfer()
                        case "unpair": hub.unpair()
                        case "pair": pair()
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
