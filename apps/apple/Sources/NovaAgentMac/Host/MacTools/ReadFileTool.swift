import Foundation
import NovaCore
import PDFKit

struct ReadFileTool: MacTool {
    let name = "read_file"
    private static let readLimit = 8_000
    private static let maxPdfBytes: Int64 = 40 * 1024 * 1024
    private static let maxPdfPages = 30
    private static let textExtensions: Set<String> = ["txt", "md", "markdown", "csv", "json", "log"]

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let rawPath = call.args["path"]?.trimmingCharacters(in: .whitespacesAndNewlines), !rawPath.isEmpty else {
            return .unavailable("File path is empty.")
        }
        guard let url = MacFileGate.resolveAllowedPath(rawPath) else {
            return .unavailable("Files can only be read inside Documents, Desktop, or Downloads.")
        }
        var isDir: ObjCBool = false
        guard FileManager.default.fileExists(atPath: url.path, isDirectory: &isDir), !isDir.boolValue else {
            return .unavailable("File not found.")
        }
        let desc = "Read file \(url.lastPathComponent)"
        return .ready(PreparedMacStep(description: desc) {
            let ext = url.pathExtension.lowercased()
            if Self.textExtensions.contains(ext) {
                guard let content = try? String(contentsOf: url, encoding: .utf8) else {
                    return ToolResult(text: "Could not read file as UTF-8 text.", isError: true, outcome: .completed, description: desc)
                }
                let truncated = content.count > Self.readLimit
                let slice = String(content.prefix(Self.readLimit))
                let out = truncated ? "\(slice)\n[truncated]" : slice
                return ToolResult(text: out, isError: false, outcome: .completed, description: desc)
            }
            if ext == "pdf" {
                let size = (try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.int64Value ?? 0
                if size > Self.maxPdfBytes {
                    return ToolResult(text: "PDF is too large to read.", isError: true, outcome: .completed, description: desc)
                }
                guard let doc = PDFDocument(url: url), !doc.isLocked else {
                    return ToolResult(text: "Could not read PDF (locked or invalid).", isError: true, outcome: .completed, description: desc)
                }
                var collected = ""
                let pageLimit = min(doc.pageCount, Self.maxPdfPages)
                var truncated = doc.pageCount > Self.maxPdfPages
                for i in 0..<pageLimit {
                    if let pageText = doc.page(at: i)?.string, !pageText.isEmpty {
                        if !collected.isEmpty { collected += "\n" }
                        collected += pageText
                    }
                    if collected.count > Self.readLimit {
                        truncated = true
                        break
                    }
                }
                if collected.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                    return ToolResult(text: "PDF has no readable text.", isError: true, outcome: .completed, description: desc)
                }
                let slice = String(collected.prefix(Self.readLimit))
                let out = truncated ? "\(slice)\n[truncated]" : slice
                return ToolResult(text: out, isError: false, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Only txt, md, csv, json, log, and pdf files can be read.", isError: true, outcome: .completed, description: desc)
        })
    }
}
