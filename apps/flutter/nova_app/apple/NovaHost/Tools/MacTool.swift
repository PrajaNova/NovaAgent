
import Foundation
import UserNotifications

struct PreparedMacStep: Sendable {
    let description: String
    let run: @Sendable () -> ToolResult
}

enum MacToolPreparation: Sendable {
    case ready(PreparedMacStep)
    case unavailable(String)
}

protocol MacTool: Sendable {
    var name: String { get }
    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation
}

struct MacToolEnv: @unchecked Sendable {
    let core: Core
    let net: NetClient
    let notesStore: NotesStore?
    let memoryStore: MemoryStore?
    let tasksStore: TasksStore?
    let skills: [Skill]
    let braveToken: @Sendable () -> String
    let onDataChanged: @Sendable (MacDataKind) -> Void
    let onTaskScheduled: @Sendable (TaskRecord) -> Void
    let onTaskUpdated: @Sendable (TaskRecord, Bool) -> Void
    let onTaskDeleted: @Sendable (Int64) -> Void

    var skillsById: [String: Skill] {
        Dictionary(uniqueKeysWithValues: skills.map { ($0.id, $0) })
    }
}

enum MacDataKind: Sendable {
    case notes
    case memory
    case tasks
}

enum MacTools {
    /// Exact allow-list of tools implemented on macOS in feature 41.
    static let allowedNames: Set<String> = [
        "search_tools",
        "device_info",
        "note",
        "list_notes",
        "delete_note",
        "forget",
        "web_search",
        "fetch_page",
        "open_app",
        "open_link",
        "set_timer",
        "remind",
        "schedule_task",
        "list_rules",
        "change_rule",
        "delete_rule",
        "find_files",
        "read_file",
        "open_file",
        "create_file",
        "send_email",
        "skill_read",
    ]

    static let all: [any MacTool] = [
        DeviceInfoTool(),
        NoteTool(),
        ListNotesTool(),
        DeleteNoteTool(),
        ForgetTool(),
        WebSearchTool(),
        FetchPageTool(),
        OpenAppTool(),
        OpenLinkTool(),
        SetTimerTool(),
        RemindTool(),
        ScheduleTaskTool(),
        ListRulesTool(),
        ChangeRuleTool(),
        DeleteRuleTool(),
        FindFilesTool(),
        ReadFileTool(),
        OpenFileTool(),
        CreateFileTool(),
        SendEmailTool(),
        SkillReadTool(),
    ]

    static let byName: [String: any MacTool] = Dictionary(uniqueKeysWithValues: all.map { ($0.name, $0) })

    static func specs(from core: Core) -> [ToolSpec] {
        #if os(macOS)
        let names = allowedNames
        #else
        let names = allowedNames.subtracting(["open_app"])
        #endif
        return core.allToolSpecs().filter { names.contains($0.name) }
    }

    static func loadSkills(core: Core, knownTools: Set<String>) -> [Skill] {
        guard let skillsDir = Bundle.main.resourceURL?.appendingPathComponent("skills", isDirectory: true),
              let entries = try? FileManager.default.contentsOfDirectory(
                  at: skillsDir,
                  includingPropertiesForKeys: [.isDirectoryKey],
                  options: [.skipsHiddenFiles]
              )
        else {
            return []
        }
        return entries
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
            .compactMap { folder in
                let id = folder.lastPathComponent
                let file = folder.appendingPathComponent("SKILL.md")
                guard let text = try? String(contentsOf: file, encoding: .utf8),
                      let skill = core.parseSkill(id: id, text: text, knownTools: Array(knownTools)),
                      skill.pickable || !skill.tools.isEmpty
                else {
                    return nil
                }
                return skill
            }
    }

    static func installedApps() -> [AppSearchItem] {
        #if !os(macOS)
        return []
        #else
        let fm = FileManager.default
        let home = PlatformSupport.home
        let roots = [
            URL(fileURLWithPath: "/Applications", isDirectory: true),
            URL(fileURLWithPath: "/System/Applications", isDirectory: true),
            URL(fileURLWithPath: "/System/Applications/Utilities", isDirectory: true),
            home.appendingPathComponent("Applications", isDirectory: true),
        ]
        var seen = Set<String>()
        var items: [AppSearchItem] = []
        for root in roots {
            guard let urls = try? fm.contentsOfDirectory(
                at: root,
                includingPropertiesForKeys: nil,
                options: [.skipsHiddenFiles]
            ) else { continue }
            for url in urls where url.pathExtension == "app" {
                let path = url.path
                guard seen.insert(path).inserted else { continue }
                let label = url.deletingPathExtension().lastPathComponent
                let key = label.lowercased()
                items.append(AppSearchItem(id: path, label: label, searchKey: key, isWork: false))
            }
        }
        return items.sorted { $0.label.localizedCaseInsensitiveCompare($1.label) == .orderedAscending }
        #endif
    }
}

/// Limits file tools strictly to `~/Documents`, `~/Desktop`, and `~/Downloads`.
enum MacFileGate {
    static var allowedRoots: [URL] {
        let home = PlatformSupport.home
        return [
            home.appendingPathComponent("Documents", isDirectory: true),
            home.appendingPathComponent("Desktop", isDirectory: true),
            home.appendingPathComponent("Downloads", isDirectory: true),
        ]
    }

    static func resolveAllowedPath(_ rawPath: String) -> URL? {
        let expanded = (rawPath as NSString).expandingTildeInPath
        guard expanded.hasPrefix("/") else { return nil }
        guard !containsHiddenControlChar(expanded) else { return nil }

        // Reject explicit traversal or hidden path segments before resolution as well.
        let rawParts = expanded.split(separator: "/")
        for part in rawParts {
            if part == ".." || (part.hasPrefix(".") && part.count > 1) {
                return nil
            }
        }

        let resolved = URL(fileURLWithPath: expanded)
            .standardizedFileURL
            .resolvingSymlinksInPath()
            .standardizedFileURL
        let resolvedPath = resolved.path

        for part in resolvedPath.split(separator: "/") {
            if part.hasPrefix(".") {
                return nil
            }
        }

        for root in allowedRoots {
            let rootResolved = root.standardizedFileURL.resolvingSymlinksInPath().standardizedFileURL.path
            let prefix = rootResolved.hasSuffix("/") ? rootResolved : rootResolved + "/"
            if resolvedPath == rootResolved || resolvedPath.hasPrefix(prefix) {
                return resolved
            }
        }
        return nil
    }

    private static func containsHiddenControlChar(_ s: String) -> Bool {
        for scalar in s.unicodeScalars {
            switch scalar.properties.generalCategory {
            case .format, .control, .privateUse, .surrogate, .unassigned, .lineSeparator, .paragraphSeparator:
                return true
            default:
                continue
            }
        }
        return false
    }
}

enum MacNotifications {
    /// Returns `nil` on success, or a human-readable error message on failure.
    static func scheduleLocal(
        identifier: String,
        title: String,
        body: String,
        trigger: UNNotificationTrigger
    ) -> String? {
        guard Bundle.main.bundleURL.pathExtension == "app" else {
            return "Notifications need NovaAgent to run as an app."
        }
        let center = UNUserNotificationCenter.current()
        let authSem = DispatchSemaphore(value: 0)
        let box = AuthResultBox()
        center.requestAuthorization(options: [.alert, .sound]) { granted, error in
            box.set(granted: granted, error: error?.localizedDescription)
            authSem.signal()
        }
        if authSem.wait(timeout: .now() + .seconds(30)) == .timedOut {
            return "Notification permission request timed out."
        }
        let (granted, authErr) = box.get()
        if let authErr {
            return "Notification error: \(authErr)"
        }
        guard granted else {
            return "Notification permission denied. Enable notifications for NovaAgent in System Settings."
        }

        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default

        let request = UNNotificationRequest(identifier: identifier, content: content, trigger: trigger)
        let addSem = DispatchSemaphore(value: 0)
        let errBox = ErrorBox()
        center.add(request) { error in
            errBox.set(error?.localizedDescription)
            addSem.signal()
        }
        if addSem.wait(timeout: .now() + .seconds(10)) == .timedOut {
            return "Timed out while scheduling notification."
        }
        if let addErr = errBox.get() {
            return "Could not schedule notification: \(addErr)"
        }
        return nil
    }

    private final class AuthResultBox: @unchecked Sendable {
        private let lock = NSLock()
        private var granted = false
        private var error: String?
        func set(granted: Bool, error: String?) {
            lock.lock(); self.granted = granted; self.error = error; lock.unlock()
        }
        func get() -> (Bool, String?) {
            lock.lock(); defer { lock.unlock() }; return (granted, error)
        }
    }

    private final class ErrorBox: @unchecked Sendable {
        private let lock = NSLock()
        private var message: String?
        func set(_ message: String?) {
            lock.lock(); self.message = message; lock.unlock()
        }
        func get() -> String? {
            lock.lock(); defer { lock.unlock() }; return message
        }
    }
}

enum MacDateParsing {
    /// Parses a datetime string like `2026-12-23T09:00`, `2026-12-23T09:00:00`, or `2026-12-23 09:00`.
    static func parseLocalDateTime(_ text: String) -> Date? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let formats = [
            "yyyy-MM-dd'T'HH:mm:ss",
            "yyyy-MM-dd'T'HH:mm",
            "yyyy-MM-dd HH:mm:ss",
            "yyyy-MM-dd HH:mm",
            "yyyy-MM-dd'T'HH:mm:ss.SSS",
        ]
        for format in formats {
            let f = DateFormatter()
            f.locale = Locale(identifier: "en_US_POSIX")
            f.timeZone = .current
            f.dateFormat = format
            if let date = f.date(from: trimmed) {
                return date
            }
        }
        let iso = ISO8601DateFormatter()
        return iso.date(from: trimmed)
    }

    static func formatLocalISO(_ date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX")
        f.timeZone = .current
        f.dateFormat = "yyyy-MM-dd'T'HH:mm:ss"
        return f.string(from: date)
    }

    static func formatShort(_ date: Date) -> String {
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US")
        f.timeZone = .current
        f.dateFormat = "EEE d MMM HH:mm"
        return f.string(from: date)
    }
}
