import AppKit
import AVFoundation
import CoreImage.CIFilterBuiltins
import SwiftUI
import TwiningCore

private func mix(_ a: Double, _ b: Double, _ k: Double) -> Double { a + (b - a) * k }
private func clamp(_ x: Double, _ a: Double = 0, _ b: Double = 1) -> Double { min(b, max(a, x)) }
private func ease(_ x: Double) -> Double { let k = clamp(x); return k * k * (3 - 2 * k) }
private func out(_ x: Double) -> Double { 1 - pow(1 - clamp(x), 3) }
private func keys(_ t: Double, _ k: [(Double, Double)]) -> Double {
    if t <= k[0].0 { return k[0].1 }
    for i in 1..<k.count where t < k[i].0 { return mix(k[i - 1].1, k[i].1, ease((t - k[i - 1].0) / (k[i].0 - k[i - 1].0))) }
    return k[k.count - 1].1
}

private func rgb(_ a: Int, _ b: Int? = nil, _ k: Double = 0) -> Color {
    func part(_ s: Int) -> Double { mix(Double(a >> s & 255), Double((b ?? a) >> s & 255), k) / 255 }
    return Color(.sRGB, red: part(16), green: part(8), blue: part(0))
}

/// How the threads, devices and sky look at one moment.
struct Pose {
    var left = 1.0, right = 1.0, twist = 1.0, amp = 0.1, devices = 0.0, day = 1.0, code = 0.0, ink = 1.0

    static func film(_ t: Double) -> Pose {
        Pose(left: keys(t, [(0, 0), (1.1, 0.36), (1.95, 0.6), (2.35, 0.36), (2.5, 0.36), (3, 1)]),
             right: keys(t, [(0.6, 0), (1.4, 0.34), (1.95, 0.6), (2.35, 0.36), (2.5, 0.36), (3, 1)]),
             twist: keys(t, [(2.7, 0), (3.1, 1)]),
             amp: keys(t, [(2.7, 0.17), (3.1, 0.12), (4, 0.12), (4.7, 0.055), (8.6, 0.055), (9, 0.022), (9.4, 0.022), (10, 0.1)]),
             devices: keys(t, [(4, 0), (4.8, 1), (9.3, 1), (9.75, 0)]),
             day: keys(t, [(0, 0), (2.8, 0.12), (3.15, 1)]))
    }

    mutating func move(to g: Pose, _ dt: Double) {
        let k = 1 - exp(-dt * 2.6), q = 1 - exp(-dt * (g.code > 0 ? 1.8 : 3.4))
        left = 1; right = 1
        twist = mix(twist, g.twist, k); amp = mix(amp, g.amp, k); devices = mix(devices, g.devices, k)
        day = mix(day, g.day, k); code = mix(code, g.code, q); ink = mix(ink, g.ink, k)
    }
}

@MainActor
final class Show {
    enum Phase { case film, pair, join, done }
    static let length = 10.0
    static let cues: [(Double, Double, String)] = [(0.25, 1.75, "Your Mac. Your phone."), (1.85, 2.85, "So close."), (3.05, 4.35, "Twining"), (4.55, 6.4, "Copy here. Paste there."), (6.6, 8.55, "Photos and files too."), (8.7, 9.9, "No server. No account.")]
    static let loads: [(Double, Double, Bool, Item.Kind)] = [(4.9, 5.7, true, .text), (6.8, 7.55, false, .image), (7.8, 8.6, true, .file)]
    typealias Item = Hub.Item

    private(set) var phase = Phase.film
    private(set) var t = 0.0, since = 0.0, clock = 0.0, flash = -9.0
    private(set) var pose = Pose.film(0)
    private(set) var plucks: [(at: Double, u: Double)] = []
    private(set) var sent: (at: Double, outgoing: Bool, kind: Item.Kind)?
    let sound = Sound()
    private let model: Model
    private var before: Date?, seen: Item?
    private let calm: Bool

    init(model: Model, calm: Bool = NSWorkspace.shared.accessibilityDisplayShouldReduceMotion) {
        self.model = model
        self.calm = calm
        seen = model.hub.last
        if calm { skip() } else { sound.play("film") }
    }

    func skip() {
        guard phase == .film else { return }
        sound.stop("film")
        pose = Pose.film(Self.length)
        enter(.pair)
    }

    private func enter(_ p: Phase) {
        phase = p
        since = 0
        if p == .pair { model.panelOpened() }
        if p == .join { sound.play("bloom"); flash = clock + 0.35 }
    }

    func step(_ now: Date) {
        advance(before.map { min(0.05, max(0, now.timeIntervalSince($0))) } ?? 0)
        before = now
    }

    func advance(_ dt: Double) {
        clock += dt
        since += dt
        plucks.removeAll { clock - $0.at > 2 }
        switch phase {
        case .film:
            if t < 3, t + dt >= 3 { flash = clock }
            t += dt
            pose = .film(t)
            if t >= Self.length { enter(.pair) }
        case .pair:
            pose.move(to: Pose(code: model.pairCode == nil ? 0 : 1, ink: model.pairCode == nil ? 1 : 0), calm ? 9 : dt)
            if model.hub.link == .connected { enter(.join) }
        case .join:
            pose.move(to: Pose(amp: 0.13), calm ? 9 : dt)
            if since > 2.4 { enter(.done) }
        case .done:
            pose.move(to: Pose(amp: 0.055, devices: 1), calm ? 9 : dt)
        }
        if let last = model.hub.last, last != seen {
            seen = last
            if phase == .done {
                sent = (clock, last.outgoing, last.kind)
                sound.play("ding", after: 1)
            }
        }
    }

    func pluck(_ u: Double) {
        guard !calm, pose.twist > 0.8, pose.ink > 0.5 else { return }
        plucks.append((clock, u))
        if plucks.count > 5 { plucks.removeFirst() }
        sound.play("pluck\(min(4, Int(u * 5)))")
    }

    var load: (u: Double, kind: Item.Kind)? {
        if phase == .film {
            return Self.loads.first { t >= $0.0 && t <= $0.1 }.map { l in
                let p = ease((t - l.0) / (l.1 - l.0))
                return (l.2 ? p : 1 - p, l.3)
            }
        }
        guard let sent, !calm, clock - sent.at < 1 else { return nil }
        let p = ease(clock - sent.at)
        return (sent.outgoing ? p : 1 - p, sent.kind)
    }

    var words: (title: String, detail: String?, age: Double, fade: Double)? {
        switch phase {
        case .film:
            guard let c = Self.cues.first(where: { t >= $0.0 && t <= $0.1 }) else { return nil }
            return (c.2, nil, t - c.0, ease((c.1 - t) / 0.22))
        case .pair: return ("Now, yours.", model.hub.notice ?? "Open Twining on your phone and scan this code.", since - 0.4, 1)
        case .join: return ("Connected.", "Your Mac and \(model.hub.devices.last?.name ?? "phone") are tied together.", since, 1)
        case .done: return ("Try it.", sent == nil ? "Copy anything on this Mac, then paste it on your phone." : "That’s all there is to it.", since, 1)
        }
    }
}

@MainActor
final class Sound {
    private var players: [String: AVAudioPlayer] = [:]
    var on = true { didSet { players.values.forEach { $0.volume = on ? 1 : 0 } } }

    init() {
        for n in ["film", "bloom", "ding"] + (0..<5).map({ "pluck\($0)" }) {
            guard let u = Bundle.main.url(forResource: n, withExtension: "m4a"), let p = try? AVAudioPlayer(contentsOf: u) else { continue }
            p.prepareToPlay()
            players[n] = p
        }
    }

    func play(_ n: String, after: Double = 0) {
        guard let p = players[n] else { return }
        p.volume = on ? 1 : 0
        p.currentTime = 0
        p.play(atTime: p.deviceCurrentTime + after)
    }

    func stop(_ n: String) { players[n]?.setVolume(0, fadeDuration: 0.4) }
    func quiet() { players.values.forEach { $0.stop() } }
}

struct Welcome: View {
    @ObservedObject var model: Model
    let show: Show
    let finish: () -> Void
    @State private var sound = true
    @State private var side: Double?

    var body: some View {
        TimelineView(.animation) { line in
            let _ = show.step(line.date)
            Scene(show: show, modules: modules, clock: show.clock)
                .overlay(alignment: .top) { title.padding(.top, 58) }
                .overlay(alignment: .bottom) {
                    if show.phase == .done {
                        Button("Start using Twining", action: finish).buttonStyle(Pill()).keyboardShortcut(.defaultAction).padding(.bottom, 34)
                    }
                }
                .overlay(alignment: .topTrailing) {
                    HStack(spacing: 18) {
                        Button { sound.toggle(); show.sound.on = sound } label: { Image(systemName: sound ? "speaker.wave.2.fill" : "speaker.slash.fill").frame(width: 24, height: 24).contentShape(.rect) }
                            .accessibilityLabel(sound ? "Turn sound off" : "Turn sound on")
                        if show.phase == .film { Button("Skip") { show.skip() }.keyboardShortcut(.cancelAction) }
                    }
                    .buttonStyle(.plain).font(.system(size: 14, weight: .medium)).foregroundStyle(.white.opacity(0.85)).padding(.horizontal, 20).padding(.top, 14)
                }
        }
        .frame(width: 960, height: 600)
        .onContinuousHover { h in
            guard case .active(let p) = h else { side = nil; return }
            let (a, b) = Scene.ends(show.pose, CGSize(width: 960, height: 600)), u = (p.x - a.x) / (b.x - a.x), s = p.y - a.y
            if let side, side * s < 0, u > 0.03, u < 0.97 { show.pluck(u) }
            side = s
        }
        .environment(\.colorScheme, .dark)
        .ignoresSafeArea()
    }

    @ViewBuilder private var title: some View {
        if let w = show.words {
            VStack(spacing: 10) {
                HStack(spacing: 13) {
                    ForEach(Array(w.title.split(separator: " ").enumerated()), id: \.offset) { i, s in
                        let k = out((w.age - Double(i) * 0.06) / 0.45)
                        Text(s).opacity(k * w.fade).offset(y: (1 - k) * 24 - (1 - w.fade) * 12)
                    }
                }
                .font(.system(size: 52, weight: .bold)).tracking(-1.4)
                if let d = w.detail {
                    Text(d).font(.system(size: 18)).foregroundStyle(.white.opacity(0.86)).opacity(out((w.age - 0.15) / 0.45))
                }
            }
            .foregroundStyle(.white)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel([w.title, w.detail].compactMap { $0 }.joined(separator: " "))
        }
    }

    private var modules: Modules? { model.pairCode.map(Modules.of) ?? Modules.last }

    private struct Pill: ButtonStyle {
        func makeBody(configuration c: Configuration) -> some View {
            c.label.font(.system(size: 16, weight: .semibold)).foregroundStyle(rgb(0x1A2FB4)).padding(.horizontal, 28).frame(height: 48)
                .background(.white, in: .capsule).shadow(color: .black.opacity(0.3), radius: 14, y: 8).scaleEffect(c.isPressed ? 0.97 : 1)
        }
    }
}

/// The pairing code as single squares, so each can fly in from the threads.
struct Modules {
    let code: String, side: Int, dots: [(x: Int, y: Int, a: Double, b: Double)]
    @MainActor static var last: Modules?

    @MainActor static func of(_ s: String) -> Modules {
        if let last, last.code == s { return last }
        let f = CIFilter.qrCodeGenerator()
        f.message = Data(s.utf8)
        f.correctionLevel = "L"
        guard let img = f.outputImage, let cg = CIContext().createCGImage(img, from: img.extent) else { return Modules(code: s, side: 1, dots: []) }
        let n = cg.width
        var px = [UInt8](repeating: 255, count: n * n)
        px.withUnsafeMutableBytes { b in
            CGContext(data: b.baseAddress, width: n, height: n, bitsPerComponent: 8, bytesPerRow: n, space: CGColorSpaceCreateDeviceGray(), bitmapInfo: 0)?
                .draw(cg, in: CGRect(x: 0, y: 0, width: n, height: n))
        }
        var r = SystemRandomNumberGenerator()
        let m = Modules(code: s, side: n, dots: (0..<n * n).filter { px[$0] < 128 }.map { ($0 % n, $0 / n, .random(in: 0...1, using: &r), .random(in: 0...1, using: &r)) })
        last = m
        return m
    }
}

private struct Scene: View {
    let show: Show, modules: Modules?
    /// Show is a reference, so without a changing value SwiftUI would never redraw.
    let clock: Double
    private static let dust: [(x: Double, y: Double, r: Double, k: Int)] = (0..<70).map { i in
        let n = Double(i), a = sin(n * 12.9898) * 43758.5453, b = sin(n * 78.233) * 24634.6345
        return (frac(a), frac(b), 0.5 + Double(i % 5) * 0.35, i % 4)
    }
    private static func frac(_ x: Double) -> Double { x - x.rounded(.down) }

    var body: some View {
        Canvas { g, size in
            sky(g, size)
            let load = show.load
            if show.pose.ink > 0.01 { rope(g, size, load?.u) }
            devices(g, size)
            if let load {
                let (a, b) = Self.ends(show.pose, size), k = clamp(min(load.u, 1 - load.u) * 9, 0.3)
                var c = g
                c.addFilter(.shadow(color: .black.opacity(0.35), radius: 7, y: 5))
                icon(c, load.kind, mix(a.x, b.x, load.u), a.y, 36 * k)
            }
            code(g, size)
        }
        .accessibilityHidden(true)
    }

    private static func layout(_ s: CGSize) -> (mw: Double, mx: Double, y: Double, ph: Double, px: Double) {
        (min(s.width * 0.33, s.height * 0.62), s.width * 0.24, s.height * 0.56, min(s.height * 0.47, s.width * 0.34), s.width * 0.8)
    }

    static func ends(_ p: Pose, _ s: CGSize) -> (CGPoint, CGPoint) {
        let l = layout(s)
        return (CGPoint(x: mix(-s.width * 0.04, l.mx + l.mw / 2 + 4, p.devices), y: l.y), CGPoint(x: mix(s.width * 1.04, l.px - l.ph * 0.245, p.devices), y: l.y))
    }

    private func sky(_ g: GraphicsContext, _ s: CGSize) {
        let p = show.pose, all = Path(CGRect(origin: .zero, size: s)), big = max(s.width, s.height), mid = CGPoint(x: s.width / 2, y: s.height * 0.56)
        g.fill(all, with: .color(rgb(0x0A0F45, 0x2746E8, p.day)))
        func pool(_ c: Color, _ at: CGPoint, _ r: Double) { g.fill(all, with: .radialGradient(Gradient(colors: [c, c.opacity(0)]), center: at, startRadius: 0, endRadius: r)) }
        pool(rgb(0x2746E8, 0x5B78FF, p.day).opacity(0.55 * clamp(p.left * 3)), CGPoint(x: 0, y: s.height * 0.9), big * 0.75)
        pool(rgb(0xF0522B, 0xFF8A68, p.day).opacity(0.3 * clamp(p.right * 3)), CGPoint(x: s.width, y: s.height * 0.1), big * 0.6)
        let f = show.clock - show.flash
        for d in Self.dust {
            var x = Self.frac(d.x + show.clock * 0.004 * d.r) * s.width, y = Self.frac(d.y - show.clock * 0.003 * d.r) * s.height
            if f >= 0, f < 3 {
                let e = out(f / 2) * (1 - f / 3) * 90 / d.r, h = max(1, hypot(x - mid.x, y - mid.y))
                x += (x - mid.x) / h * e; y += (y - mid.y) / h * e
            }
            g.fill(Path(ellipseIn: CGRect(x: x - d.r, y: y - d.r, width: d.r * 2, height: d.r * 2)), with: .color((d.k == 1 ? rgb(0xFFB49C) : .white).opacity(0.16 + 0.12 * Double(d.k))))
        }
        for delay in [0, 0.18] where f - delay > 0 && f < 1.8 {
            let e = out((f - delay) / 1.6), r = e * big * 0.55
            g.stroke(Path(ellipseIn: CGRect(x: mid.x - r, y: mid.y - r, width: r * 2, height: r * 2)), with: .color(.white.opacity((1 - e) * 0.5)), lineWidth: mix(16, 1, e))
        }
    }

    private func rope(_ g: GraphicsContext, _ s: CGSize, _ load: Double?) {
        let p = show.pose, (a, b) = Self.ends(p, s), len = b.x - a.x, amp = p.amp * min(s.height, s.width * 0.9), turns = p.devices > 0.5 ? 4.0 : 6
        let wide = min(s.width, s.height * 1.6), width = mix(max(6, wide * 0.0125), max(4.5, wide * 0.008), p.devices), t = show.clock
        func at(_ k: Int, _ u: Double) -> (CGPoint, Double) {
            let second = k == 1, w = t * 0.8
            let ph: Double = turns * .pi * u + (second ? .pi : 0) + t * 0.55
            var o: Double = p.twist * amp * sin(ph) * ease(min(u, 1 - u) * 7)
            let side: Double = second ? 0.38 : -0.38, slow: Double = 0.55 * sin(u * 5 + w + (second ? 2 : 0)), fast: Double = 0.25 * sin(u * 11 - w * 1.3)
            o += (1 - p.twist) * amp * (side + slow + fast)
            if let load {
                let d: Double = (u - load) * len / 46, q: Double = sin(ph)
                let push: Double = q / (abs(q) + 0.22)
                o += push * 30 * exp(-d * d) * p.twist
            }
            for k in show.plucks {
                let e = t - k.at, tent: Double = u < k.u ? u / k.u : (1 - u) / (1 - k.u)
                o += 18 * exp(-e * 3.2) * sin(e * 48) * tent
            }
            let depth: Double = cos(ph) * p.twist + (second ? -0.2 : 0.2) * (1 - p.twist)
            return (CGPoint(x: a.x + len * u, y: a.y + o), depth)
        }
        var back: [(Int, Path)] = [], front: [(Int, Path)] = []
        for k in 0..<2 {
            let h = k == 1 ? p.right : p.left
            guard h > 0.004 else { continue }
            var path = Path(), up: Bool?
            for i in 0...150 {
                let f = Double(i) / 150 * h, q = at(k, k == 1 ? 1 - f : f), z = q.1 >= 0
                if up == nil { path.move(to: q.0); up = z } else {
                    path.addLine(to: q.0)
                    if z != up { if up! { front.append((k, path)) } else { back.append((k, path)) }; path = Path(); path.move(to: q.0); up = z }
                }
            }
            if up! { front.append((k, path)) } else { back.append((k, path)) }
            if h < 0.995 {
                let q = at(k, k == 1 ? 1 - h : h).0, r = width * 6, c = k == 1 ? rgb(0xFF8A68) : rgb(0xB9C6FF)
                g.fill(Path(ellipseIn: CGRect(x: q.x - r, y: q.y - r, width: r * 2, height: r * 2)), with: .radialGradient(Gradient(colors: [c.opacity(0.56), c.opacity(0)]), center: q, startRadius: 0, endRadius: r))
            }
        }
        let style = StrokeStyle(lineWidth: width, lineCap: .round, lineJoin: .round), colors = [rgb(0x9DB0FF, 0xFFFFFF, p.day), rgb(0xFF8A68)]
        var layer = g
        layer.opacity = p.ink
        layer.drawLayer { c in
            for (k, path) in back {
                c.stroke(path, with: .color(colors[k]), style: style)
                c.stroke(path, with: .color(rgb(0x0A1466).opacity(0.28 * p.twist)), style: style)
            }
            for (k, path) in front {
                c.stroke(path, with: .color(colors[k]), style: style)
                c.stroke(path.offsetBy(dx: 0, dy: -width * 0.22), with: .color(.white.opacity(0.5)), style: StrokeStyle(lineWidth: width * 0.2, lineCap: .round, lineJoin: .round))
            }
        }
    }

    private func box(_ x: Double, _ y: Double, _ w: Double, _ h: Double, _ r: Double) -> Path { Path(roundedRect: CGRect(x: x, y: y, width: w, height: h), cornerRadius: r) }

    private func photo(_ g: GraphicsContext, _ x: Double, _ y: Double, _ w: Double, _ h: Double, _ r: Double) {
        var c = g
        c.clip(to: box(x, y, w, h, r))
        c.fill(box(x, y, w, h, 0), with: .linearGradient(Gradient(colors: [rgb(0xFFB27A), rgb(0xFFE3C2)]), startPoint: CGPoint(x: x, y: y), endPoint: CGPoint(x: x, y: y + h)))
        c.fill(Path(ellipseIn: CGRect(x: x + w * 0.68 - h * 0.13, y: y + h * 0.25, width: h * 0.26, height: h * 0.26)), with: .color(rgb(0xFFF6E6)))
        c.fill(Path { p in p.move(to: CGPoint(x: x, y: y + h * 0.72)); p.addQuadCurve(to: CGPoint(x: x + w * 0.62, y: y + h * 0.74), control: CGPoint(x: x + w * 0.3, y: y + h * 0.3)); p.addLine(to: CGPoint(x: x + w, y: y + h)); p.addLine(to: CGPoint(x: x, y: y + h)) }, with: .color(rgb(0x4A62D8)))
        c.fill(Path { p in p.move(to: CGPoint(x: x + w * 0.25, y: y + h)); p.addQuadCurve(to: CGPoint(x: x + w * 1.1, y: y + h * 0.9), control: CGPoint(x: x + w * 0.72, y: y + h * 0.42)); p.addLine(to: CGPoint(x: x + w, y: y + h)) }, with: .color(rgb(0x2238A8)))
    }

    private func icon(_ g: GraphicsContext, _ kind: Hub.Item.Kind, _ x: Double, _ y: Double, _ z: Double) {
        if kind == .image { return photo(g, x - z * 0.62, y - z * 0.47, z * 1.24, z * 0.94, z * 0.14) }
        g.fill(box(x - z * 0.42, y - z / 2, z * 0.84, z, z * 0.14), with: .color(kind == .file ? rgb(0xFF8A68) : .white))
        for (dy, l) in [(-0.2, 0.5), (0, 0.5), (0.2, 0.3)] {
            g.fill(box(x - z * 0.25, y + z * (dy - 0.0375), z * l, z * 0.075, 0), with: .color(kind == .file ? .white : rgb(0x2746E8)))
        }
    }

    private func devices(_ g: GraphicsContext, _ s: CGSize) {
        let o = ease(show.pose.devices * 1.6 - 0.6), film = show.phase == .film, t = film ? show.t : 0
        guard o > 0 else { return }
        var g = g
        g.opacity = o
        g.translateBy(x: 0, y: (1 - o) * 30)
        let l = Self.layout(s), mh = l.mw * 0.64, x = l.mx - l.mw / 2, y = l.y - mh / 2, u = l.mw / 100, ink = rgb(0x10143A)
        func text(_ v: String, _ size: Double, _ w: Font.Weight, _ c: Color, _ at: CGPoint) { g.draw(Text(v).font(.system(size: size, weight: w)).foregroundStyle(c), at: at, anchor: .leading) }
        g.fill(Path(ellipseIn: CGRect(x: l.mx - l.mw * 0.6, y: y + mh + u * 1.8, width: l.mw * 1.2, height: u * 6.4)), with: .color(rgb(0x02062E).opacity(0.33)))
        g.fill(box(x, y, l.mw, mh, u * 4), with: .color(rgb(0x0B0D1C)))
        g.fill(box(x + u * 1.8, y + u * 1.8, l.mw - u * 3.6, mh - u * 3.6, u * 2.4), with: .linearGradient(Gradient(colors: [rgb(0xC9D3FF), rgb(0x8FA3FF)]), startPoint: CGPoint(x: x, y: y), endPoint: CGPoint(x: x + l.mw, y: y + mh)))
        g.fill(box(x - u * 6, y + mh, l.mw + u * 12, u * 3.4, u * 1.7), with: .color(rgb(0x141832)))
        g.fill(box(l.mx - u * 8, y + mh, u * 16, u * 1.3, u * 0.6), with: .color(rgb(0x02041A)))
        g.fill(UnevenRoundedRectangle(topLeadingRadius: u * 2.4, topTrailingRadius: u * 2.4).path(in: CGRect(x: x + u * 1.8, y: y + u * 1.8, width: l.mw - u * 3.6, height: u * 5)), with: .color(.white.opacity(0.63)))
        for k in [1.0, -1] {
            g.stroke(Strand(twist: 1, gap: 0, sign: k, turns: 2, amplitude: u * 1.3).path(in: CGRect(x: x + l.mw - u * 16, y: y + u * 1.8, width: u * 7, height: u * 5)), with: .color(ink), lineWidth: u * 0.6)
        }
        g.fill(box(x + u * 8, y + u * 12, u * 50, mh - u * 20, u * 2.6), with: .color(.white))
        text("Notes", u * 4.4, .semibold, ink, CGPoint(x: x + u * 12, y: y + u * 18))
        let sel = film ? ease((t - 4.65) / 0.3) * (1 - ease((t - 6) / 0.3)) : 0
        g.fill(box(x + u * 11, y + u * 24, u * 44 * sel, u * 7, u), with: .color(rgb(0xB9C6FF)))
        text("Table for two, 7 pm", u * 3.9, .medium, ink, CGPoint(x: x + u * 12, y: y + u * 27.6))
        for (dy, w) in [(35.0, 38.0), (41, 30)] { g.fill(box(x + u * 12, y + u * dy, u * w, u * 2.4, u * 1.2), with: .color(rgb(0xDDE1F3))) }
        let pm = film ? out((t - 7.5) / 0.4) : 1
        if pm > 0 {
            var c = g
            c.opacity = o * pm
            let z = u * 30 * mix(0.6, 1, pm)
            c.fill(box(x + u * 76 - z / 2 - u * 1.2, y + u * 34 - z * 0.38 - u * 1.2, z + u * 2.4, z * 0.76 + u * 2.4, u * 2.4), with: .color(.white))
            photo(c, x + u * 76 - z / 2, y + u * 34 - z * 0.38, z, z * 0.76, u * 1.8)
        }
        let ph = l.ph, pw = ph * 0.49, px = l.px - pw / 2, py = l.y - ph / 2, w = ph / 100, z = pw - w * 8
        g.fill(box(px - w * 1.8, py - w * 1.8, pw + w * 3.6, ph + w * 3.6, w * 9.5), with: .color(rgb(0x0B0D1C)))
        g.fill(box(px, py, pw, ph, w * 7.8), with: .color(rgb(0xF5F6FD)))
        g.fill(box(l.px - w * 4, py + w * 2.4, w * 8, w * 2, w), with: .color(rgb(0x0B0D1C)))
        let ap = film ? out((t - 5.65) / 0.4) : 1
        if ap > 0 {
            g.opacity = o * ap
            g.fill(box(px + w * 4, py + w * (8 + 4 * ap), z, w * 12, w * 4), with: .color(rgb(0x2746E8)))
            text("Table for two, 7 pm", w * 3.9, .medium, .white, CGPoint(x: px + w * 6.4, y: py + w * (14 + 4 * ap)))
            g.opacity = o
        }
        let lift = 1 + 0.09 * (film ? ease((t - 6.5) / 0.3) * (1 - ease((t - 7) / 0.3)) : 0)
        photo(g, l.px - z / 2 * lift, py + w * (41 - 12 * lift), z * lift, w * 24 * lift, w * 4)
        let af = film ? out((t - 8.55) / 0.35) : 1
        if af > 0 {
            g.opacity = o * af
            g.fill(box(px + w * 4, py + w * 58, z, w * 14, w * 4), with: .color(.white))
            icon(g, .file, px + w * 11, py + w * 65, w * 8)
            text("Holiday.mov", w * 4.1, .semibold, ink, CGPoint(x: px + w * 17, y: py + w * 63))
            text("4.2 GB", w * 3.7, .regular, rgb(0x555A7C), CGPoint(x: px + w * 17, y: py + w * 68.2))
        }
    }

    private func code(_ g: GraphicsContext, _ s: CGSize) {
        let q = show.pose.code
        guard q > 0.01, let m = modules else { return }
        let z = s.height * 0.5, d = z / Double(m.side), pad = d * 3, x0 = s.width / 2 - z / 2, y0 = s.height * 0.6 - z / 2, plate = ease(q * 1.8 - 0.8)
        g.fill(box(x0 - pad, y0 - pad, z + pad * 2, z + pad * 2, d * 4), with: .color(.white.opacity(plate)))
        if q > 0.995 {
            var all = Path()
            for i in m.dots { all.addRect(CGRect(x: x0 + Double(i.x) * d, y: y0 + Double(i.y) * d, width: d + 0.3, height: d + 0.3)) }
            return g.fill(all, with: .color(rgb(0x10143A)))
        }
        for i in m.dots {
            let k = ease(clamp(q * 1.7 - i.a * 0.7)), u = (Double(i.x) + i.b) / Double(m.side)
            let wave: Double = show.pose.amp * s.height * sin(u * 6 * .pi)
            let sx: Double = s.width * u, sy: Double = s.height * 0.56 + (i.a > 0.5 ? wave : -wave)
            let arc: Double = sin(k * .pi) * (i.a - 0.5) * s.height * 0.3
            let r = CGRect(x: mix(sx, x0 + Double(i.x) * d, k), y: mix(sy, y0 + Double(i.y) * d, k) + arc, width: d + 0.3, height: d + 0.3)
            g.fill(Path(r), with: .color(rgb(i.a > 0.5 ? 0xFFFFFF : 0xFF8A68, 0x10143A, ease(k * 1.6 - 0.6)).opacity(clamp(k * 5))))
        }
    }
}
