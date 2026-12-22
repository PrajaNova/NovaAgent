import Foundation
import NovaCore

struct FindFilesTool: MacTool {
    let name = "find_files"
    private static let defaultLimit = 10
    private static let maxScanned = 5_000

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        let query = call.args["query"]?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() ?? ""
        let folderArg = call.args["folder"]?.trimmingCharacters(in: .whitespacesAndNewlines)
        let kindArg = call.args["kind"]?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let periodArg = call.args["period"]?.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let dateArg = call.args["date"]?.trimmingCharacters(in: .whitespacesAndNewlines)
        let limit = min(Self.defaultLimit, max(1, call.args["limit"].flatMap(Int.init) ?? Self.defaultLimit))

        let roots = Self.selectRoots(folderArg)
        let desc = query.isEmpty ? "Find files" : "Find files matching \"\(query)\""
        return .ready(PreparedMacStep(description: desc) {
            let fm = FileManager.default
            var matches: [(url: URL, modified: Date, size: Int64)] = []
            var scanned = 0
            let queryTerms = query.split(separator: " ").map(String.init)
            let cutoff = Self.periodCutoff(periodArg, now: now)
            let exactDay = dateArg.flatMap { Self.parseDay($0) }

            let keys: [URLResourceKey] = [.isRegularFileKey, .isSymbolicLinkKey, .contentModificationDateKey, .fileSizeKey]
            for root in roots {
                guard let enumerator = fm.enumerator(
                    at: root,
                    includingPropertiesForKeys: keys,
                    options: [.skipsHiddenFiles, .skipsPackageDescendants]
                ) else { continue }
                for case let url as URL in enumerator {
                    scanned += 1
                    if scanned > Self.maxScanned { break }
                    guard let vals = try? url.resourceValues(forKeys: Set(keys)),
                          vals.isRegularFile == true,
                          vals.isSymbolicLink != true,
                          MacFileGate.resolveAllowedPath(url.path) != nil
                    else { continue }
                    let nameLower = url.lastPathComponent.lowercased()
                    if !queryTerms.isEmpty && !queryTerms.allSatisfy({ nameLower.contains($0) }) {
                        continue
                    }
                    if let kindArg, !kindArg.isEmpty, !Self.matchesKind(url: url, kind: kindArg) {
                        continue
                    }
                    let modified = vals.contentModificationDate ?? .distantPast
                    if let cutoff, modified < cutoff.start || modified >= cutoff.end {
                        continue
                    }
                    if let exactDay, !Calendar.current.isDate(modified, inSameDayAs: exactDay) {
                        continue
                    }
                    let size = Int64(vals.fileSize ?? 0)
                    matches.append((url, modified, size))
                }
            }

            matches.sort { $0.modified > $1.modified }
            let top = matches.prefix(limit)
            if top.isEmpty {
                return ToolResult(text: "No matching files found.", isError: false, outcome: .completed, description: desc)
            }
            let fmt = DateFormatter()
            fmt.locale = Locale(identifier: "en_US_POSIX")
            fmt.dateFormat = "yyyy-MM-dd HH:mm"
            let lines = top.map { entry in
                let sizeStr = Self.formatSize(entry.size)
                return "\(entry.url.path) (\(fmt.string(from: entry.modified)), \(sizeStr))"
            }
            return ToolResult(text: lines.joined(separator: "\n"), isError: false, outcome: .completed, description: desc)
        })
    }

    private static func selectRoots(_ folder: String?) -> [URL] {
        let home = FileManager.default.homeDirectoryForCurrentUser
        guard let folder = folder?.lowercased(), !folder.isEmpty else {
            return MacFileGate.allowedRoots
        }
        switch folder {
        case "documents":
            return [home.appendingPathComponent("Documents", isDirectory: true)]
        case "desktop":
            return [home.appendingPathComponent("Desktop", isDirectory: true)]
        case "download", "downloads":
            return [home.appendingPathComponent("Downloads", isDirectory: true)]
        default:
            return MacFileGate.allowedRoots
        }
    }

    private static func matchesKind(url: URL, kind: String) -> Bool {
        let ext = url.pathExtension.lowercased()
        switch kind {
        case "pdf": return ext == "pdf"
        case "doc": return ["txt", "md", "markdown", "doc", "docx", "rtf", "pdf", "csv", "json"].contains(ext)
        case "image": return ["png", "jpg", "jpeg", "heic", "gif", "webp", "tiff"].contains(ext)
        case "screenshot": return ["png", "jpg", "jpeg"].contains(ext) && url.lastPathComponent.lowercased().contains("screenshot")
        case "video": return ["mp4", "mov", "mkv", "m4v", "avi"].contains(ext)
        case "audio": return ["mp3", "m4a", "wav", "aac", "flac", "ogg"].contains(ext)
        default: return true
        }
    }

    private static func periodCutoff(_ period: String?, now: Date) -> (start: Date, end: Date)? {
        let cal = Calendar.current
        let todayStart = cal.startOfDay(for: now)
        guard let tomorrow = cal.date(byAdding: .day, value: 1, to: todayStart) else { return nil }
        switch period {
        case "today":
            return (todayStart, tomorrow)
        case "yesterday":
            guard let yStart = cal.date(byAdding: .day, value: -1, to: todayStart) else { return nil }
            return (yStart, todayStart)
        case "last_7_days":
            guard let start = cal.date(byAdding: .day, value: -6, to: todayStart) else { return nil }
            return (start, tomorrow)
        case "last_30_days":
            guard let start = cal.date(byAdding: .day, value: -29, to: todayStart) else { return nil }
            return (start, tomorrow)
        default:
            return nil
        }
    }

    private static func parseDay(_ text: String) -> Date? {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.dateFormat = "yyyy-MM-dd"
        return f.date(from: text)
    }

    private static func formatSize(_ bytes: Int64) -> String {
        if bytes >= 1_000_000 { return String(format: "%.1f MB", Double(bytes) / 1_000_000.0) }
        if bytes >= 1_000 { return "\(bytes / 1_000) KB" }
        return "\(bytes) B"
    }
}
