import CoreImage.CIFilterBuiltins
import SwiftUI
import TwiningCore

struct Panel: View {
    @ObservedObject var model: Model
    @State private var over = false
    @State private var bead: Double?
    @State private var sure = false
    @Environment(\.accessibilityReduceMotion) private var calm

    private var hub: Hub { model.hub }
    private var on: Bool { hub.link == .connected }

    var body: some View {
        VStack(spacing: 0) {
            header
            if model.showSettings { settings } else if hub.link == .unpaired { pairing } else { paired }
        }
        .padding(14)
        .frame(width: 300)
        .onChange(of: hub.last) { _, item in if let item { travel(item) } }
    }

    private var header: some View {
        HStack {
            if model.showSettings {
                Button { model.showSettings = false } label: { Image(systemName: "chevron.left").font(.system(size: 13, weight: .semibold)) }
                    .buttonStyle(Round()).accessibilityLabel("Back")
            }
            Text(model.showSettings ? "Settings" : "Twining").font(.system(size: 15, weight: .semibold))
            Spacer()
            if on, !model.showSettings {
                Button { hub.setPaused(!hub.paused) } label: { Image(systemName: hub.paused ? "play.fill" : "pause.fill").font(.system(size: 12)) }
                    .buttonStyle(Round())
                    .accessibilityLabel(hub.paused ? "Resume sharing" : "Pause sharing")
            }
            if !model.showSettings {
                Button { model.showSettings = true } label: { Image(systemName: "gearshape.fill").font(.system(size: 13)) }
                    .buttonStyle(Round()).accessibilityLabel("Settings")
            }
        }
        .frame(height: 34)
    }

    // MARK: Pairing

    @ViewBuilder private var pairing: some View {
        if let code = model.pairCode, let img = Self.qr(code) {
            Image(nsImage: img).interpolation(.none).resizable().frame(width: 196, height: 196)
                .padding(12).background(.white, in: .rect(cornerRadius: 14)).padding(.vertical, 8)
                .accessibilityLabel("Pairing code")
            Text("Scan with Twining on your phone").fontWeight(.semibold)
            Text(hub.notice ?? "This code works once. Both devices need to be on the same Wi-Fi.")
                .font(.system(size: 12)).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(.top, 3)
        } else {
            Text(hub.notice ?? "Getting ready…").foregroundStyle(.secondary).padding(.vertical, 40)
        }
    }

    private static func qr(_ s: String) -> NSImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(s.utf8)
        f.correctionLevel = "L"
        guard let out = f.outputImage, let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return NSImage(cgImage: cg, size: out.extent.size)
    }

    // MARK: Paired

    @ViewBuilder private var paired: some View {
        Strands(twined: on && !hub.paused, apart: !on, bead: hub.moving.map { m in
            let p = Double(m.done) / Double(max(m.total, 1))
            return m.outgoing ? p : 1 - p
        } ?? bead)
        HStack {
            Text("Mac")
            Spacer()
            Text(hub.peer?.name ?? "Phone").lineLimit(1)
        }
        .font(.system(size: 12, weight: .medium))
        Text(!on ? "Can't find your phone" : hub.paused ? "Paused" : "Connected").fontWeight(.semibold).padding(.top, 4)
        if let hint {
            Text(hint).font(.system(size: 12)).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(.top, 2)
                .fixedSize(horizontal: false, vertical: true)
        }
        VStack(spacing: 10) {
            if let m = hub.moving { moving(m) } else if let i = hub.last { last(i) }
            if !model.large.isEmpty, on, !hub.paused { large }
            if on, !hub.paused { drop }
        }
        .padding(.top, 12)
    }

    private var hint: String? {
        if let n = hub.notice { return n }
        if !on { return "Check both are on the same Wi-Fi. Twining reconnects by itself." }
        return hub.paused ? "Nothing is being shared." : nil
    }

    private func last(_ i: Hub.Item) -> some View {
        TimelineView(.periodic(from: .now, by: 30)) { t in
            let ago = t.date.timeIntervalSince(i.date) < 60 ? "just now" : i.date.formatted(.relative(presentation: .named))
            let size = i.kind == .text ? "" : i.size.formatted(.byteCount(style: .file)) + " · "
            let place = i.url.map { "In \($0.deletingLastPathComponent().lastPathComponent)" }
            Card(symbol: i.kind.symbol, title: i.name, detail: size + (place ?? "\(i.outgoing ? "Sent" : "Received") \(ago)")) {
                if let url = i.url {
                    Button("Show") { NSWorkspace.shared.activateFileViewerSelecting([url]) }.buttonStyle(Pill()).accessibilityLabel("Show in Finder")
                } else {
                    Image(systemName: "checkmark").foregroundStyle(Theme.mac).fontWeight(.semibold).accessibilityHidden(true)
                }
            }
        }
    }

    private func moving(_ m: Hub.Moving) -> some View {
        let rate = m.rate > 0 ? ", \(short(Int64(m.rate)))/s" : ""
        return Card(symbol: "doc", title: m.name, detail: "\(amount(m))\(rate)", progress: Double(m.done) / Double(max(m.total, 1))) {
            Button { hub.cancelTransfer() } label: { Image(systemName: "xmark").font(.system(size: 11, weight: .bold)) }
                .buttonStyle(Round()).accessibilityLabel("Cancel transfer")
        }
    }

    private func amount(_ m: Hub.Moving) -> String {
        let done = short(m.done), total = short(m.total)
        return done.suffix(2) == total.suffix(2) ? "\(done.dropLast(3)) of \(total)" : "\(done) of \(total)"
    }

    /// Whole megabytes, one decimal for gigabytes, so the line fits and doesn't flicker.
    private func short(_ n: Int64) -> String {
        n < 1_000_000_000 ? "\((n + 500_000) / 1_000_000) MB" : String(format: "%.1f GB", Double(n) / 1e9)
    }

    private var large: some View {
        let n = model.large.count
        return Card(symbol: "doc", title: n == 1 ? model.large[0].lastPathComponent : "\(n) files", detail: "Large, so not sent yet") {
            Button("Send") { model.sendLarge() }.buttonStyle(Pill())
        }
    }

    private var drop: some View {
        Text("Drop files to send").font(.system(size: 12)).foregroundStyle(over ? AnyShapeStyle(.white) : AnyShapeStyle(.secondary))
            .frame(maxWidth: .infinity, minHeight: 48)
            .background { if over { RoundedRectangle(cornerRadius: 13).fill(Theme.button) } }
            .overlay { if !over { RoundedRectangle(cornerRadius: 13).strokeBorder(.tertiary, style: .init(lineWidth: 1.5, dash: [4, 4])) } }
            .contentShape(.rect)
            .scaleEffect(over && !calm ? 1.03 : 1)
            .animation(.spring(response: 0.3, dampingFraction: 0.8), value: over)
            .dropDestination(for: URL.self) { urls, _ in model.drop(urls) } isTargeted: { over = $0 }
    }

    // MARK: Settings

    @ViewBuilder private var settings: some View {
        VStack(spacing: 0) {
            setting("Save files to") {
                Menu(model.folder.lastPathComponent) {
                    if !model.usesDefaultFolder { Button("Downloads") { model.save(to: nil) } }
                    Button("Choose Folder…") { model.chooseFolder() }
                    Button("Show in Finder") { NSWorkspace.shared.open(model.folder) }
                }
                .fixedSize().frame(maxWidth: 150, alignment: .trailing)
            }
            Divider()
            setting("Copy received files", "So you can paste them straight away") {
                Toggle("Copy received files", isOn: Binding(get: { model.copiesFiles }, set: { model.copiesFiles = $0 })).labelsHidden()
            }
            Divider()
            setting("Open at login") {
                Toggle("Open at login", isOn: Binding(get: { model.opensAtLogin }, set: { model.opensAtLogin = $0 })).labelsHidden()
            }
            Divider()
            setting("Update automatically") {
                Toggle("Update automatically", isOn: Binding(get: { model.updatesItself }, set: { model.updatesItself = $0 })).labelsHidden()
            }
            Divider()
            UpdateRow(updater: model.updater)
        }
        .toggleStyle(.switch).controlSize(.small).tint(Theme.mac)
        .padding(.horizontal, 12)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
        .padding(.top, 8)
        HStack {
            if let peer = hub.peer {
                Button(sure ? "Click again to unpair" : "Unpair \(peer.name)") {
                    if sure { sure = false; model.showSettings = false; hub.unpair() } else {
                        sure = true
                        Task { try? await Task.sleep(for: .seconds(3)); sure = false }
                    }
                }
                .lineLimit(1).foregroundStyle(sure ? AnyShapeStyle(Theme.phone) : AnyShapeStyle(.primary))
            }
            Spacer()
            Button("Quit Twining") { NSApp.terminate(nil) }
        }
        .buttonStyle(.plain).font(.system(size: 12)).padding(.top, 14)
    }

    private func setting(_ title: String, _ detail: String? = nil, @ViewBuilder control: () -> some View) -> some View {
        HStack {
            VStack(alignment: .leading, spacing: 1) {
                Text(title)
                if let detail { Text(detail).font(.system(size: 11)).foregroundStyle(.secondary).accessibilityHidden(true) }
            }
            .fixedSize()
            Spacer(minLength: 8)
            control()
        }
        .frame(minHeight: 42)
    }

    private func travel(_ i: Hub.Item) {
        guard !calm, i.kind != .file else { return }
        bead = i.outgoing ? 0 : 1
        withAnimation(.spring(response: 0.75, dampingFraction: 1)) { bead = i.outgoing ? 1 : 0 } completion: { bead = nil }
    }
}

private struct UpdateRow: View {
    @ObservedObject var updater: Updater

    var body: some View {
        HStack {
            VStack(alignment: .leading, spacing: 1) {
                Text("Version \(updater.version)")
                if let detail { Text(detail).font(.system(size: 11)).foregroundStyle(.secondary).fixedSize(horizontal: false, vertical: true) }
            }
            Spacer(minLength: 8)
            if case .ready = updater.state { Button("Update") { updater.install() } } else {
                Button("Check") { updater.check() }.disabled(updater.state == .checking)
            }
        }
        .frame(minHeight: 42)
    }

    private var detail: String? {
        switch updater.state {
        case .idle: nil
        case .checking: "Checking…"
        case .current: "Up to date"
        case .ready(let v): "Version \(v) is ready"
        case .failed(let why): why
        }
    }
}

private extension Hub.Item.Kind {
    var symbol: String { switch self { case .text: "textformat"; case .image: "photo"; case .file: "doc" } }
}

private struct Card<End: View>: View {
    var symbol: String, title: String, detail: String, progress: Double?
    @ViewBuilder var end: End

    init(symbol: String, title: String, detail: String, progress: Double? = nil, @ViewBuilder end: () -> End) {
        self.symbol = symbol
        self.title = title
        self.detail = detail
        self.progress = progress
        self.end = end()
    }

    var body: some View {
        HStack(spacing: 11) {
            Image(systemName: symbol).font(.system(size: 17)).foregroundStyle(Theme.mac)
                .frame(width: 40, height: 40).background(.quaternary, in: .rect(cornerRadius: 9)).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 2) {
                Text(title).lineLimit(1).truncationMode(.middle)
                Text(detail).font(.system(size: 12)).foregroundStyle(.secondary).lineLimit(1).monospacedDigit()
                if let progress {
                    GeometryReader { g in
                        Capsule().fill(.quaternary)
                        Capsule().fill(Theme.phone).frame(width: g.size.width * progress)
                    }
                    .frame(height: 5).padding(.top, 4)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            end
        }
        .padding(10)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
    }
}

private extension View {
    /// Liquid Glass where the system has it. For controls only: glass cards on a glass panel hurt legibility.
    @ViewBuilder func glass(_ tint: Color?, fallback: AnyShapeStyle, in shape: some Shape) -> some View {
        if #available(macOS 26, *) { glassEffect(.regular.tint(tint).interactive(), in: shape) } else { background(fallback, in: shape) }
    }
}

private struct Round: ButtonStyle {
    func makeBody(configuration c: Configuration) -> some View {
        c.label.frame(width: 32, height: 32).glass(nil, fallback: AnyShapeStyle(.quaternary), in: Circle()).contentShape(.circle)
            .scaleEffect(c.isPressed ? 0.94 : 1).animation(.easeOut(duration: 0.1), value: c.isPressed)
    }
}

private struct Pill: ButtonStyle {
    func makeBody(configuration c: Configuration) -> some View {
        c.label.fontWeight(.semibold).foregroundStyle(.white).padding(.horizontal, 14).frame(height: 30)
            .glass(Theme.button, fallback: AnyShapeStyle(Theme.button), in: Capsule())
            .scaleEffect(c.isPressed ? 0.96 : 1).animation(.easeOut(duration: 0.1), value: c.isPressed)
    }
}
