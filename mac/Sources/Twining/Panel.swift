import SwiftUI
import TwiningCore

struct Panel: View {
    @ObservedObject var model: Model
    @State private var over = false
    @State private var bead: Double?
    @Environment(\.accessibilityReduceMotion) private var calm

    private var hub: Hub { model.hub }
    private var on: Bool { hub.link == .connected }

    var body: some View {
        VStack(spacing: 0) {
            header
            switch model.page {
            case .settings: settings
            case .add: AddDevice(model: model)
            case .me: Editor(name: hub.name, icon: hub.icon, hint: "Your other devices see this name.") { hub.setMe(name: $0, icon: $1) }
            case .device(let id): if let d = hub.devices.first(where: { $0.id == id }) { DevicePage(hub: hub, device: d).id(id) }
            case .home: if hub.link == .unpaired { AddDevice(model: model) } else { paired }
            }
        }
        .padding(14)
        .frame(width: 300)
        .onChange(of: hub.last) { _, item in if let item { travel(item) } }
    }

    private var header: some View {
        HStack {
            if model.page != .home {
                Button { model.page = back } label: { Image(systemName: "chevron.left").font(.system(size: 13, weight: .semibold)) }
                    .buttonStyle(Round()).accessibilityLabel("Back")
            }
            Text(title).font(.system(size: 15, weight: .semibold)).lineLimit(1)
            Spacer()
            if model.page == .home {
                if on {
                    Button { hub.setPaused(!hub.paused) } label: { Image(systemName: hub.paused ? "play.fill" : "pause.fill").font(.system(size: 12)) }
                        .buttonStyle(Round())
                        .accessibilityLabel(hub.paused ? "Resume sharing" : "Pause sharing")
                }
                Button { model.page = .settings } label: { Image(systemName: "gearshape.fill").font(.system(size: 13)) }
                    .buttonStyle(Round()).accessibilityLabel("Settings")
            }
        }
        .frame(height: 34)
    }

    private var back: Model.Page { model.page == .settings ? .home : .settings }

    private var title: String {
        switch model.page {
        case .home: "Twining"
        case .settings: "Settings"
        case .add: "Add a device"
        case .me: "This Mac"
        case .device(let id): hub.devices.first { $0.id == id }?.name ?? ""
        }
    }

    // MARK: Paired

    @ViewBuilder private var paired: some View {
        Strands(twined: on && !hub.paused, apart: !on, bead: hub.moving.first.map { m in
            let p = Double(m.done) / Double(max(m.total, 1))
            return m.outgoing ? p : 1 - p
        } ?? bead)
        HStack {
            Text("Mac")
            Spacer()
            Text(many ? "\(hub.devices.count) devices" : hub.devices[0].name).lineLimit(1)
        }
        .font(.system(size: 12, weight: .medium))
        Text(status).fontWeight(.semibold).padding(.top, 4)
        if let hint {
            Text(hint).font(.system(size: 12)).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(.top, 2)
                .fixedSize(horizontal: false, vertical: true)
        }
        VStack(spacing: 10) {
            if many, model.large.isEmpty || !model.asks { list }
            if !model.large.isEmpty, model.canDrop { if model.asks { picker } else { large } }
            ForEach(hub.moving) { moving($0) }
            if hub.moving.isEmpty, let i = hub.last { last(i) }
            if model.canDrop, model.large.isEmpty { drop }
        }
        .padding(.top, 12)
    }

    private var many: Bool { hub.devices.count > 1 }

    private var status: String {
        let there = hub.devices.count(where: \.connected)
        if !on { return many ? "Can't find your devices" : "Can't find \(hub.devices[0].name)" }
        if hub.paused { return "Paused" }
        if !many, hub.devices[0].paused { return "Paused on \(hub.devices[0].name)" }
        return there < hub.devices.count ? "Connected to \(there) of \(hub.devices.count)" : "Connected"
    }

    private var hint: String? {
        if let n = hub.notice { return n }
        if !on { return "Check they're on the same Wi-Fi. Twining reconnects by itself." }
        return hub.paused ? "Nothing is being shared." : nil
    }

    private var list: some View {
        VStack(spacing: 0) {
            ForEach(hub.devices) { d in
                if d.id != hub.devices.first?.id { Divider() }
                Button { model.page = .device(d.id) } label: { DeviceRow(device: d) }.buttonStyle(.plain)
            }
        }
        .padding(.horizontal, 12)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
    }

    private var picker: some View {
        VStack(alignment: .leading, spacing: 0) {
            HStack {
                VStack(alignment: .leading, spacing: 1) {
                    Text("Send to").font(.system(size: 12)).foregroundStyle(.secondary)
                    Text(waiting).lineLimit(1).truncationMode(.middle).fontWeight(.medium)
                }
                Spacer()
                Button { model.keepLarge() } label: { Image(systemName: "xmark").font(.system(size: 11, weight: .bold)) }
                    .buttonStyle(Round()).accessibilityLabel("Don't send")
            }
            .padding(.bottom, 6)
            ForEach(hub.devices) { d in
                let able = d.connected && !d.paused, ticked = able && model.chosen.contains(d.id)
                Button { model.chosen.formSymmetricDifference([d.id]) } label: {
                    DeviceRow(device: d, ticked: ticked)
                }
                .buttonStyle(.plain).disabled(!able).opacity(able ? 1 : 0.45)
                .accessibilityAddTraits(ticked ? .isSelected : [])
            }
            let n = model.chosen.intersection(model.ready.map(\.id)).count
            Button(n > 1 ? "Send to \(n) devices" : "Send") { model.sendLarge() }
                .buttonStyle(Pill(wide: true)).disabled(n == 0).opacity(n == 0 ? 0.45 : 1).padding(.top, 8)
        }
        .padding(12)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
    }

    private var waiting: String { model.large.count == 1 ? model.large[0].lastPathComponent : "\(model.large.count) files" }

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
        let device = hub.devices.first { $0.id == m.device }?.name ?? ""
        let detail = many ? "\(m.outgoing ? "To" : "From") \(device), \(m.done * 100 / max(m.total, 1))%" : "\(amount(m))\(rate)"
        return Card(symbol: "doc", title: m.name, detail: detail, progress: Double(m.done) / Double(max(m.total, 1))) {
            Button { hub.cancelTransfer(m.id) } label: { Image(systemName: "xmark").font(.system(size: 11, weight: .bold)) }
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
        Card(symbol: "doc", title: waiting, detail: "Large, so not sent yet") {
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
            Button { model.page = .me } label: { DeviceRow(icon: hub.icon, name: hub.name, detail: "This Mac") }.buttonStyle(.plain)
            ForEach(hub.devices) { d in
                Divider()
                Button { model.page = .device(d.id) } label: { DeviceRow(device: d) }.buttonStyle(.plain)
            }
            Divider()
            Button { model.page = .add } label: { DeviceRow(icon: nil, name: "Add a device", detail: nil) }.buttonStyle(.plain)
        }
        .padding(.horizontal, 12)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
        .padding(.top, 8)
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

struct Card<End: View>: View {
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
        if #available(macOS 26, *), !Theme.flat { glassEffect(.regular.tint(tint).interactive(), in: shape) } else { background(fallback, in: shape) }
    }
}

struct Round: ButtonStyle {
    func makeBody(configuration c: Configuration) -> some View {
        c.label.frame(width: 32, height: 32).glass(nil, fallback: AnyShapeStyle(.quaternary), in: Circle()).contentShape(.circle)
            .scaleEffect(c.isPressed ? 0.94 : 1).animation(.easeOut(duration: 0.1), value: c.isPressed)
    }
}

struct Pill: ButtonStyle {
    var wide = false
    func makeBody(configuration c: Configuration) -> some View {
        c.label.fontWeight(.semibold).foregroundStyle(.white).padding(.horizontal, 14).frame(maxWidth: wide ? .infinity : nil).frame(height: 30)
            .glass(Theme.button, fallback: AnyShapeStyle(Theme.button), in: Capsule())
            .scaleEffect(c.isPressed ? 0.96 : 1).animation(.easeOut(duration: 0.1), value: c.isPressed)
    }
}
