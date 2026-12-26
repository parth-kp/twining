import AppKit
import SwiftUI

/// One strand. `twist` 1 is twined, 0 relaxed; `gap` 1 is broken in the middle.
struct Strand: Shape {
    var twist: Double, gap: Double
    var sign: Double, turns = 4, amplitude: Double, from = 0.0, to = 1.0

    var animatableData: AnimatablePair<Double, Double> {
        get { .init(twist, gap) }
        set { twist = newValue.first; gap = newValue.second }
    }

    func path(in r: CGRect) -> Path {
        var p = Path()
        let cut = 0.5 - 0.16 * gap
        for (a, b) in gap > 0.02 ? [(0, cut), (1 - cut, 1)] : [(from, to)] {
            for i in 0...60 {
                let t = a + (b - a) * Double(i) / 60
                let o = sign * amplitude * (twist * sin(Double(turns) * .pi * t) + (1 - twist) * 0.55 * sin(.pi * t))
                let pt = CGPoint(x: r.minX + r.width * t, y: r.midY + o)
                i == 0 ? p.move(to: pt) : p.addLine(to: pt)
            }
        }
        return p
    }
}

struct Strands: View {
    var twined: Bool, apart: Bool, bead: Double?
    @Environment(\.accessibilityReduceMotion) private var calm

    var body: some View {
        let twist = twined ? 1.0 : 0, gap = apart ? 1.0 : 0
        let style = StrokeStyle(lineWidth: 4, lineCap: .round, lineJoin: .round)
        ZStack {
            Strand(twist: twist, gap: gap, sign: 1, amplitude: 17).stroke(Theme.mac, style: style)
            Strand(twist: twist, gap: gap, sign: -1, amplitude: 17).stroke(Theme.phone, style: style)
            ForEach([1, 3], id: \.self) { i in
                Strand(twist: twist, gap: 0, sign: 1, amplitude: 17, from: (Double(i) - 0.3) / 4, to: (Double(i) + 0.3) / 4)
                    .stroke(Theme.mac, style: style).opacity(twined && !apart ? 1 : 0)
            }
            if let bead {
                GeometryReader { g in
                    Circle().fill(Theme.phone).stroke(.background, lineWidth: 3).frame(width: 19, height: 19)
                        .position(x: g.size.width * bead, y: g.size.height / 2)
                }
            }
        }
        .padding(.horizontal, 6)
        .frame(height: 56)
        .animation(calm ? nil : .spring(response: 0.55, dampingFraction: 1), value: twined)
        .animation(calm ? nil : .spring(response: 0.5, dampingFraction: 1), value: apart)
        .accessibilityHidden(true)
    }
}

enum StrandIcon {
    /// The app icon's loop in one colour, with a gap where one strand passes over the other.
    static let menuBar: NSImage = {
        let img = NSImage(size: NSSize(width: 22, height: 16), flipped: false) { r in
            func draw(_ sign: Double, _ width: Double, from: Double = 0, to: Double = 1) {
                let shape = Strand(twist: 1, gap: 0, sign: sign, turns: 2, amplitude: 4.9, from: from, to: to)
                let b = NSBezierPath(cgPath: shape.path(in: r.insetBy(dx: 2, dy: 0)).cgPath)
                b.lineWidth = width
                b.lineCapStyle = width > 3 ? .butt : .round
                b.lineJoinStyle = .round
                b.stroke()
            }
            NSColor.black.setStroke()
            draw(-1, 2.2)
            NSGraphicsContext.current?.compositingOperation = .destinationOut
            draw(1, 4.6, from: 0.4, to: 0.6)
            NSGraphicsContext.current?.compositingOperation = .sourceOver
            draw(1, 2.2)
            return true
        }
        img.isTemplate = true
        return img
    }()
}

enum Theme {
    /// Glass comes out black in pictures drawn without a screen.
    nonisolated(unsafe) static var flat = false
    static let mac = dynamic(0x2746E8, 0x8EA2FF), phone = dynamic(0xF0522B, 0xFF8A68)
    static let button = Color(red: 0.15, green: 0.27, blue: 0.91)
    private static func dynamic(_ light: Int, _ dark: Int) -> Color {
        Color(nsColor: NSColor(name: nil) { a in
            let v = a.bestMatch(from: [.aqua, .darkAqua]) == .darkAqua ? dark : light
            return NSColor(srgbRed: Double(v >> 16) / 255, green: Double(v >> 8 & 255) / 255, blue: Double(v & 255) / 255, alpha: 1)
        })
    }
}
