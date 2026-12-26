import Foundation

public enum SafeName {
    public static func clean(_ raw: String) -> String {
        let last = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? ""
        let bad = CharacterSet.controlCharacters.union(CharacterSet(charactersIn: ":"))
        var s = String(String.UnicodeScalarView(last.unicodeScalars.map { bad.contains($0) ? "_" : $0 }))
        s = s.trimmingCharacters(in: .whitespaces)
        while s.hasPrefix(".") { s.removeFirst() }
        if s.isEmpty { return "file" }
        guard s.utf8.count > 200 else { return s }
        let ext = String((s as NSString).pathExtension.prefix(20))
        var stem = (s as NSString).deletingPathExtension
        while stem.utf8.count > 170 { stem.removeLast() }
        return ext.isEmpty ? stem : "\(stem).\(ext)"
    }

    public static func free(_ name: String, in dir: URL) -> URL {
        let stem = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var url = dir.appendingPathComponent(name), n = 2
        while FileManager.default.fileExists(atPath: url.path) {
            url = dir.appendingPathComponent(ext.isEmpty ? "\(stem) \(n)" : "\(stem) \(n).\(ext)")
            n += 1
        }
        return url
    }
}
