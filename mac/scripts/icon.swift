import AppKit
// swift icon.swift <out.iconset>
let out = CommandLine.arguments[1]
try FileManager.default.createDirectory(atPath: out, withIntermediateDirectories: true)
func draw(_ px: Int) -> Data {
    let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: px, pixelsHigh: px, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
    NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
    let s = CGFloat(px) / 1024
    let box = NSRect(x: 100 * s, y: 100 * s, width: 824 * s, height: 824 * s)
    NSGradient(starting: NSColor(srgbRed: 0.13, green: 0.25, blue: 0.86, alpha: 1), ending: NSColor(srgbRed: 0.29, green: 0.41, blue: 1, alpha: 1))!
        .draw(in: NSBezierPath(roundedRect: box, xRadius: 186 * s, yRadius: 186 * s), angle: 90)
    func strand(_ sign: Double, _ a: Double, _ b: Double, _ c: NSColor) {
        let p = NSBezierPath()
        for i in 0...80 {
            let t = a + (b - a) * Double(i) / 80
            let pt = NSPoint(x: (262 + 500 * t) * s, y: (512 - sign * 140 * sin(2 * .pi * t)) * s)
            i == 0 ? p.move(to: pt) : p.line(to: pt)
        }
        p.lineWidth = 62 * s
        p.lineCapStyle = .round
        p.lineJoinStyle = .round
        c.setStroke()
        p.stroke()
    }
    strand(1, 0, 1, .white)
    strand(-1, 0, 1, NSColor(srgbRed: 1, green: 0.54, blue: 0.41, alpha: 1))
    strand(1, 0.35, 0.65, .white)
    return rep.representation(using: .png, properties: [:])!
}
for n in [16, 32, 128, 256, 512] {
    try draw(n).write(to: URL(fileURLWithPath: "\(out)/icon_\(n)x\(n).png"))
    try draw(n * 2).write(to: URL(fileURLWithPath: "\(out)/icon_\(n)x\(n)@2x.png"))
}
