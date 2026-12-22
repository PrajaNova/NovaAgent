import AppKit
import Foundation
import NovaCore

struct CreateFileTool: MacTool {
    let name = "create_file"
    private static let maxContentLength = 50_000

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let rawName = call.args["name"]?.trimmingCharacters(in: .whitespacesAndNewlines), !rawName.isEmpty else {
            return .unavailable("File name is empty.")
        }
        guard let content = call.args["content"] else {
            return .unavailable("File content is missing.")
        }
        if content.count > Self.maxContentLength {
            return .unavailable("File content is too long (max \(Self.maxContentLength) characters).")
        }
        let ext = Self.normalizeExt(call.args["kind"] ?? "txt")
        let safeBase = Self.sanitizeName(rawName, ext: ext)
        let dir = FileManager.default.homeDirectoryForCurrentUser
            .appendingPathComponent("Documents/NovaAgent", isDirectory: true)
        let desc = "Create file \(safeBase) in Documents/NovaAgent"
        return .ready(PreparedMacStep(description: desc) {
            let fm = FileManager.default
            do {
                try fm.createDirectory(at: dir, withIntermediateDirectories: true)
            } catch {
                return ToolResult(text: "Could not create Documents/NovaAgent: \(error.localizedDescription)", isError: true, outcome: .completed, description: desc)
            }
            let fileName = Self.uniqueFileName(safeBase) { candidate in
                fm.fileExists(atPath: dir.appendingPathComponent(candidate).path)
            }
            let dest = dir.appendingPathComponent(fileName)
            guard let resolved = MacFileGate.resolveAllowedPath(dest.path) else {
                return ToolResult(text: "Destination path is not allowed.", isError: true, outcome: .completed, description: desc)
            }
            do {
                if ext == "pdf" {
                    guard let data = Self.renderPdf(text: content) else {
                        return ToolResult(text: "Could not generate PDF.", isError: true, outcome: .completed, description: desc)
                    }
                    try data.write(to: resolved, options: .atomic)
                } else {
                    try content.write(to: resolved, atomically: true, encoding: .utf8)
                }
                return ToolResult(text: "Saved \(resolved.path).", isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not save file: \(error.localizedDescription)", isError: true, outcome: .completed, description: desc)
            }
        })
    }

    private static func normalizeExt(_ raw: String) -> String {
        switch raw.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "md", "markdown": return "md"
        case "pdf": return "pdf"
        default: return "txt"
        }
    }

    private static func sanitizeName(_ raw: String, ext: String) -> String {
        let last = raw.split(whereSeparator: { $0 == "/" || $0 == "\\" }).last.map(String.init) ?? raw
        let filtered = String(last.filter { $0.isLetter || $0.isNumber || $0 == " " || $0 == "." || $0 == "_" || $0 == "-" })
            .trimmingCharacters(in: .whitespaces)
        let lowerSuffix = ".\(ext)"
        let withoutExt = filtered.lowercased().hasSuffix(lowerSuffix)
            ? String(filtered.dropLast(lowerSuffix.count))
            : filtered
        let trimmed = withoutExt.trimmingCharacters(in: CharacterSet(charactersIn: " ."))
        let cleaned = trimmed.isEmpty ? "file" : String(trimmed.prefix(80))
        return "\(cleaned).\(ext)"
    }

    private static func uniqueFileName(_ name: String, exists: (String) -> Bool) -> String {
        if !exists(name) { return name }
        let url = URL(fileURLWithPath: name)
        let ext = url.pathExtension
        let stem = url.deletingPathExtension().lastPathComponent
        var n = 2
        while true {
            let candidate = ext.isEmpty ? "\(stem)-\(n)" : "\(stem)-\(n).\(ext)"
            if !exists(candidate) { return candidate }
            n += 1
        }
    }

    private static func renderPdf(text: String) -> Data? {
        let pageRect = CGRect(x: 0, y: 0, width: 595, height: 842)
        let margin: CGFloat = 40
        let textRect = pageRect.insetBy(dx: margin, dy: margin)
        let data = NSMutableData()
        guard let consumer = CGDataConsumer(data: data as CFMutableData) else { return nil }
        var mediaBox = pageRect
        guard let ctx = CGContext(consumer: consumer, mediaBox: &mediaBox, nil) else { return nil }

        let attrs: [NSAttributedString.Key: Any] = [
            .font: NSFont.systemFont(ofSize: 12),
            .foregroundColor: NSColor.black,
        ]
        let attrString = NSAttributedString(string: text, attributes: attrs)
        let framesetter = CTFramesetterCreateWithAttributedString(attrString)
        var currentRange = CFRange(location: 0, length: 0)
        let totalLength = CFAttributedStringGetLength(attrString)

        repeat {
            ctx.beginPage(mediaBox: &mediaBox)
            let path = CGPath(rect: textRect, transform: nil)
            let frame = CTFramesetterCreateFrame(framesetter, currentRange, path, nil)
            CTFrameDraw(frame, ctx)
            let visible = CTFrameGetVisibleStringRange(frame)
            ctx.endPage()
            currentRange = CFRange(location: visible.location + visible.length, length: 0)
        } while currentRange.location < totalLength && currentRange.location > 0

        ctx.closePDF()
        return data as Data
    }
}
