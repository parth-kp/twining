import CoreImage.CIFilterBuiltins
import SwiftUI
import TwiningCore

func symbol(_ icon: String) -> String {
    switch icon {
    case "laptop": "laptopcomputer"
    case "desktop": "desktopcomputer"
    case "phone": "iphone"
    case "tablet": "ipad"
    case "home": "house"
    case "work": "briefcase"
    case "game": "gamecontroller"
    case "music": "music.note"
    default: icon
    }
}

struct DeviceRow: View {
    var icon: String?, name: String, detail: String?, ticked: Bool?, link = true

    init(icon: String?, name: String, detail: String?) { self.icon = icon; self.name = name; self.detail = detail }

    init(device d: Hub.Device, ticked: Bool? = nil) {
        icon = d.icon
        name = d.name
        detail = !d.connected ? "Away" : d.paused ? "Paused" : "Connected"
        self.ticked = ticked
        link = ticked == nil
    }

    var body: some View {
        HStack(spacing: 10) {
            Image(systemName: icon.map(symbol) ?? "plus").font(.system(size: 14)).foregroundStyle(Theme.mac).frame(width: 24).accessibilityHidden(true)
            Text(name).lineLimit(1).truncationMode(.middle)
            Spacer(minLength: 6)
            if let detail { Text(detail).font(.system(size: 12)).foregroundStyle(.secondary).fixedSize() }
            if let ticked {
                Image(systemName: ticked ? "checkmark.circle.fill" : "circle").font(.system(size: 17)).foregroundStyle(ticked ? AnyShapeStyle(Theme.mac) : AnyShapeStyle(.tertiary)).accessibilityHidden(true)
            } else if link {
                Image(systemName: "chevron.right").font(.system(size: 10, weight: .semibold)).foregroundStyle(.tertiary).accessibilityHidden(true)
            }
        }
        .frame(minHeight: 38).contentShape(.rect)
        .accessibilityElement(children: .combine)
    }
}

/// A name and an icon. Saved shortly after typing stops, and when the page closes.
struct Editor: View {
    @State var name: String
    @State var icon: String
    var hint: String
    var save: (String, String) -> Void
    @State private var saved: String?

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            TextField("Name", text: $name).textFieldStyle(.roundedBorder).controlSize(.large).onSubmit(commit)
            LazyVGrid(columns: Array(repeating: GridItem(.flexible(), spacing: 6), count: 6), spacing: 6) {
                ForEach(Icon.all, id: \.self) { i in
                    Button { icon = i; commit() } label: {
                        Image(systemName: symbol(i)).font(.system(size: 16)).frame(maxWidth: .infinity, minHeight: 38)
                            .foregroundStyle(i == icon ? AnyShapeStyle(.white) : AnyShapeStyle(.primary))
                            .background(i == icon ? AnyShapeStyle(Theme.button) : AnyShapeStyle(.quaternary), in: .rect(cornerRadius: 9))
                            .contentShape(.rect)
                    }
                    .buttonStyle(.plain).accessibilityLabel(i.capitalized).accessibilityAddTraits(i == icon ? .isSelected : [])
                }
            }
            Text(hint).font(.system(size: 12)).foregroundStyle(.secondary)
        }
        .padding(12)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
        .padding(.top, 8)
        .task(id: name) {
            if saved == nil { saved = name + icon }
            try? await Task.sleep(for: .seconds(0.8))
            if !Task.isCancelled { commit() }
        }
        .onDisappear(perform: commit)
    }

    private func commit() {
        guard let saved, saved != name + icon else { return }
        self.saved = name + icon
        save(name, icon)
    }
}

struct DevicePage: View {
    var hub: Hub, device: Hub.Device
    @State private var sure = false

    var body: some View {
        Editor(name: device.name, icon: device.icon, hint: "Only changes how it looks on this Mac.") { hub.setDevice(device.id, name: $0, icon: $1) }
        Button(sure ? "Click again to unpair" : "Unpair") {
            if sure { hub.unpair(device.id) } else {
                sure = true
                Task { try? await Task.sleep(for: .seconds(3)); sure = false }
            }
        }
        .buttonStyle(.plain).font(.system(size: 12)).foregroundStyle(sure ? AnyShapeStyle(Theme.phone) : AnyShapeStyle(.primary))
        .frame(maxWidth: .infinity, alignment: .leading).padding(.top, 14)
    }
}

struct AddDevice: View {
    @ObservedObject var model: Model
    @State private var address = ""

    private var hub: Hub { model.hub }

    var body: some View {
        switch hub.pairing {
        case .compare(let digits, let name):
            question(digits, name)
        case .connecting, .waiting:
            VStack(spacing: 12) {
                ProgressView().controlSize(.small)
                Text(waiting).foregroundStyle(.secondary).multilineTextAlignment(.center)
                Button("Cancel") { model.page == .add ? (model.page = .settings) : hub.closePairing() }.buttonStyle(.plain).font(.system(size: 12))
            }
            .frame(maxWidth: .infinity).padding(.vertical, 40)
        case .idle, .failed: start
        }
    }

    private var waiting: String { if case .waiting(let n) = hub.pairing { "Now press They match on \(n)." } else { "Connecting…" } }

    private func question(_ digits: String, _ name: String) -> some View {
        VStack(spacing: 0) {
            Text("Does \(name) show the same number?").fontWeight(.semibold).multilineTextAlignment(.center).padding(.top, 14)
            Text(digits.prefix(3) + " " + digits.suffix(3)).font(.system(size: 38, weight: .semibold, design: .rounded)).monospacedDigit().padding(.vertical, 14)
                .accessibilityLabel(digits.map(String.init).joined(separator: " "))
            Button("They match") { hub.confirm(true) }.buttonStyle(Pill(wide: true))
            Button("They don't") { hub.confirm(false) }.buttonStyle(.plain).frame(height: 34)
        }
    }

    @ViewBuilder private var start: some View {
        if let code = model.pairCode, let img = Self.qr(code) {
            Image(nsImage: img).interpolation(.none).resizable().frame(width: 176, height: 176)
                .padding(12).background(.white, in: .rect(cornerRadius: 14)).padding(.vertical, 8)
                .accessibilityLabel("Pairing code")
            Text("Scan with Twining on your phone").fontWeight(.semibold)
            Text(note).font(.system(size: 12)).foregroundStyle(.secondary).multilineTextAlignment(.center).padding(.top, 3)
                .fixedSize(horizontal: false, vertical: true)
            computers
        } else {
            Text(hub.notice ?? "Getting ready…").foregroundStyle(.secondary).padding(.vertical, 40)
        }
    }

    private var note: String {
        if case .failed(let why) = hub.pairing { return why }
        return hub.notice ?? "This code works once. Both devices need to be on the same Wi-Fi."
    }

    private var computers: some View {
        VStack(alignment: .leading, spacing: 0) {
            Text("Or pick another computer").font(.system(size: 12, weight: .medium)).padding(.top, 10)
            if hub.nearby.isEmpty { Text("Open Add a device in Twining on it, and it shows up here.").font(.system(size: 12)).foregroundStyle(.secondary).padding(.vertical, 6).fixedSize(horizontal: false, vertical: true) }
            ForEach(hub.nearby) { c in
                Button { hub.pair(with: c) } label: { DeviceRow(icon: "laptop", name: c.name, detail: c.canPair ? nil : "Needs Twining 1.3") }
                    .buttonStyle(.plain).disabled(!c.canPair).opacity(c.canPair ? 1 : 0.5)
            }
            HStack {
                TextField("Or type its address", text: $address).textFieldStyle(.roundedBorder).onSubmit(connect)
                if !address.isEmpty { Button("Connect", action: connect).buttonStyle(Pill()) }
            }
            .padding(.top, 2)
            if let mine = hub.addresses.first {
                Text("This Mac's address is \(mine)\(hub.port.map { $0 == 47811 ? "" : ":\($0)" } ?? "")").font(.system(size: 11)).foregroundStyle(.secondary).textSelection(.enabled).padding(.vertical, 7)
            }
        }
        .padding(.horizontal, 12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.background.opacity(0.65), in: .rect(cornerRadius: 13))
        .padding(.top, 12)
    }

    private func connect() { hub.pair(address: address) }

    private static func qr(_ s: String) -> NSImage? {
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(s.utf8)
        f.correctionLevel = "L"
        guard let out = f.outputImage, let cg = CIContext().createCGImage(out, from: out.extent) else { return nil }
        return NSImage(cgImage: cg, size: out.extent.size)
    }
}
