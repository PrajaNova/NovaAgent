import Foundation
import UserNotifications

/// Owns scheduled rules on macOS and iOS: CRUD over `TasksStore` (Rust core), rule validation via
/// `Core.ruleFromArgs`, run execution through the same `TurnBrain.runTurn` loop as chat (`TurnSource.task`),
/// macOS timers with `UserNotifications` when done, and foreground catch-up on iOS/macOS.
@MainActor
final class RulesScheduler {
    static let maxReplyTokens: Int32 = 256
    static let minFreeTokens: Int32 = 400
    static let timeoutSeconds: TimeInterval = 150
    static let sendWithinMs: Int64 = 12 * 60 * 60 * 1000
    nonisolated static let failedMessage = "I couldn't do this. Open NovaAgent and ask me again."
    nonisolated static let tooSlowMessage = "took too long"
    private static let baselinesKey = "nova.rules.baselines"

    /// Starter rules offered when the Scheduled screen is empty (mirrors Android `SUGGESTED_RULES`).
    static let suggestedRules: [[String: Any]] = [
        [
            "title": "Morning briefing",
            "description": "Weekdays at 07:00 · your calendar, the weather and news",
            "request": "Give me my calendar for today, the weather and the top news",
            "time": "07:00",
            "days": "weekdays",
        ],
        [
            "title": "Evening catch-up",
            "description": "Every day at 21:00 · a summary of messages you missed",
            "request": "Sum up the messages I missed today",
            "time": "21:00",
            "days": "daily",
        ],
        [
            "title": "Weekly note review",
            "description": "Sundays at 18:00 · the notes you saved this week",
            "request": "List the notes I saved this week",
            "time": "18:00",
            "days": "sunday",
        ],
    ]

    private unowned let engine: NovaEngine
    private let defaults: UserDefaults
    private var timers: [Int64: Timer] = [:]
    private var runningIds: Set<Int64> = []
    private var turnSeq: Int64 = 1_000_000

    init(engine: NovaEngine, defaults: UserDefaults = .standard) {
        self.engine = engine
        self.defaults = defaults
    }

    // MARK: - CRUD

    func all() -> [TaskRecord] {
        (try? engine.tasksStore?.all()) ?? []
    }

    func get(_ id: Int64) -> TaskRecord? {
        (try? engine.tasksStore?.get(id: id)) ?? nil
    }

    func add(_ record: TaskRecord) throws -> Int64 {
        guard let store = engine.tasksStore else {
            throw HostError(code: "failed", message: "Tasks store is unavailable.")
        }
        var clean = record
        clean.id = 0
        clean.lastRunMs = 0
        clean.lastResult = ""
        let id = try store.insert(record: clean)
        clean.id = id
        setBaseline(id, atMs: nowMs())
        engine.dataChanged(.tasks)
        arm(task: clean)
        return id
    }

    func update(_ record: TaskRecord, keepNameIfMissing: Bool = false) throws {
        guard let store = engine.tasksStore else {
            throw HostError(code: "failed", message: "Tasks store is unavailable.")
        }
        let existing = try store.get(id: record.id)
        var next = record
        if keepNameIfMissing, let existing {
            next.name = existing.name
        }
        try store.update(record: next)
        if existing == nil || existing!.time != next.time || existing!.days != next.days || (!existing!.enabled && next.enabled) {
            setBaseline(next.id, atMs: nowMs())
        }
        engine.dataChanged(.tasks)
        arm(task: next)
    }

    func setEnabled(_ id: Int64, enabled: Bool) throws {
        guard let store = engine.tasksStore else {
            throw HostError(code: "failed", message: "Tasks store is unavailable.")
        }
        try store.setEnabled(id: id, enabled: enabled)
        if enabled {
            setBaseline(id, atMs: nowMs())
        }
        engine.dataChanged(.tasks)
        if let task = get(id) {
            arm(task: task)
        } else {
            disarm(id: id)
        }
    }

    func delete(_ id: Int64) throws {
        guard let store = engine.tasksStore else {
            throw HostError(code: "failed", message: "Tasks store is unavailable.")
        }
        _ = try store.delete(id: id)
        removeBaseline(id)
        disarm(id: id)
        engine.dataChanged(.tasks)
    }

    func runs(_ id: Int64) -> [RunRecord] {
        (try? engine.tasksStore?.runs(taskId: id)) ?? []
    }

    /// Called by `ScheduleTaskTool` after inserting a rule so its baseline prevents an immediate due run.
    func scheduleCreated(_ task: TaskRecord) {
        setBaseline(task.id, atMs: nowMs())
        arm(task: task)
    }

    func scheduleUpdated(_ task: TaskRecord, resetBaseline: Bool) {
        if resetBaseline {
            setBaseline(task.id, atMs: nowMs())
        }
        arm(task: task)
    }

    func scheduleDeleted(_ id: Int64) {
        removeBaseline(id)
        disarm(id: id)
    }

    // MARK: - Scheduling

    func armAll() {
        #if os(macOS)
        let activeIds = Set(all().map(\.id))
        for id in timers.keys where !activeIds.contains(id) {
            disarm(id: id)
        }
        for task in all() {
            arm(task: task)
        }
        #endif
    }

    func arm(task: TaskRecord) {
        #if os(macOS)
        disarm(id: task.id)
        guard task.enabled, task.trigger == "time",
              let nextDate = Self.nextRun(for: task, after: Date())
        else { return }
        let interval = max(1, nextDate.timeIntervalSinceNow)
        let taskId = task.id
        let timer = Timer.scheduledTimer(withTimeInterval: interval, repeats: false) { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                if let current = self.get(taskId), current.enabled, current.trigger == "time" {
                    self.runNow(taskId)
                    self.arm(task: current)
                }
            }
        }
        timers[taskId] = timer
        #endif
    }

    func disarm(id: Int64) {
        timers.removeValue(forKey: id)?.invalidate()
    }

    /// Runs any enabled timed rule whose latest scheduled time has passed since its last run or creation/edit.
    /// Used on iOS whenever the app opens/foregrounds (no background execution), and on macOS to catch missed runs.
    func checkDueRules(now: Date = Date()) {
        let nowWallMs = Int64(now.timeIntervalSince1970 * 1000)
        for task in all() where task.enabled && task.trigger == "time" {
            guard let latest = Self.latestRun(for: task, beforeOrAt: now) else { continue }
            let latestMs = Int64(latest.timeIntervalSince1970 * 1000)
            let baseline = baselineMs(for: task.id)
            if baseline == nil && task.lastRunMs == 0 {
                // Rule existed before baselines were tracked and has never run: wait for its next time.
                setBaseline(task.id, atMs: nowWallMs)
                continue
            }
            let since = max(task.lastRunMs, baseline ?? 0)
            if latestMs > since {
                setBaseline(task.id, atMs: nowWallMs)
                runNow(task.id)
            }
        }
    }

    // MARK: - Execution (same turn loop as chat)

    /// Runs the rule once now without changing its schedule; ignores duplicate requests while it is running.
    func runNow(_ id: Int64) {
        guard !runningIds.contains(id), let task = get(id) else { return }
        runningIds.insert(id)
        let startMs = nowMs()
        setBaseline(id, atMs: startMs)

        let deliverNorm = task.deliver.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let deliversToNotify = deliverNorm.isEmpty || deliverNorm == "notify" || deliverNorm == "me"
        let supported = task.trigger == "time" && task.action == "agent" && deliversToNotify
        if !supported {
            let why = "messaging isn't supported on \(PlatformSupport.osName)"
            recordAndNotify(task: task, atMs: startMs, result: "failed: \(why)", detail: why, notifyBody: why, failed: true)
            runningIds.remove(id)
            return
        }

        let request = task.request.trimmingCharacters(in: .whitespacesAndNewlines)
        if request.isEmpty {
            let why = "no request set"
            recordAndNotify(task: task, atMs: startMs, result: "failed: \(why)", detail: why, notifyBody: why, failed: true)
            runningIds.remove(id)
            return
        }

        if let reminder = Self.reminderText(for: request) {
            recordAndNotify(task: task, atMs: startMs, result: "notified", detail: reminder, notifyBody: reminder, failed: false)
            runningIds.remove(id)
            return
        }

        turnSeq += 1
        let turnId = turnSeq
        let activeModel = engine.models.activeModel
        let llmOptions = engine.models.loadOptions(for: activeModel)
        engine.modelSlot.setLoadOptions(opts: llmOptions)

        let engineRef = engine
        let env = MacToolEnv(
            core: engine.core,
            net: engine.net,
            notesStore: engine.notesStore,
            memoryStore: engine.memoryStore,
            tasksStore: engine.tasksStore,
            skills: engine.chat.skills,
            braveToken: { Keychain.get(Keychain.braveTokenKey) ?? "" },
            onDataChanged: { kind in Task { @MainActor in engineRef.dataChanged(kind) } },
            onTaskScheduled: { saved in Task { @MainActor in engineRef.rules.scheduleCreated(saved) } },
            onTaskUpdated: { saved, resetBaseline in Task { @MainActor in engineRef.rules.scheduleUpdated(saved, resetBaseline: resetBaseline) } },
            onTaskDeleted: { id in Task { @MainActor in engineRef.rules.scheduleDeleted(id) } }
        )

        let state = RuleRunState()
        let host = RuleMacHost(
            request: request,
            env: env,
            options: llmOptions,
            modelId: activeModel.id,
            isCancelled: { state.isTimedOut() }
        )
        let config = TurnConfig(
            maxTokens: Self.maxReplyTokens,
            minFreeTokens: Self.minFreeTokens,
            specs: engine.chat.specs,
            skills: engine.chat.skills,
            learns: false,
            frontApp: nil,
            allowList: [],
            pickedSkill: nil
        )
        let brainRef = engine.brain
        let slotRef = engine.modelSlot
        let tracesRef = engine.tracesStore
        let handle = TurnHandle(slot: slotRef)
        let listener = RuleTurnListener(state: state)

        let timeoutNs = UInt64(Self.timeoutSeconds * 1_000_000_000)
        let timeoutTask = Task.detached {
            do {
                try await Task.sleep(nanoseconds: timeoutNs)
                state.markTimedOut()
                handle.cancel()
            } catch {}
        }

        let thread = Thread { [weak self] in
            // hosted: nil — nova-policy forbids hosted models for TurnSource.task.
            brainRef.runTurn(
                turnId: turnId,
                input: request,
                history: [],
                config: config,
                host: host,
                slot: slotRef,
                hosted: nil,
                source: .task,
                listener: listener,
                handle: handle,
                traces: tracesRef
            )
            timeoutTask.cancel()

            let snapshot = state.snapshot()
            let (result, detail, failed): (String, String, Bool)
            if snapshot.timedOut {
                (result, detail, failed) = ("failed: \(Self.tooSlowMessage)", Self.tooSlowMessage, true)
            } else if let error = snapshot.failure {
                let why = error.trimmingCharacters(in: .whitespacesAndNewlines)
                let msg = why.isEmpty ? "the model couldn't answer" : why
                (result, detail, failed) = ("failed: \(msg)", msg, true)
            } else {
                let answer = snapshot.text.trimmingCharacters(in: .whitespacesAndNewlines)
                if answer.isEmpty {
                    (result, detail, failed) = ("failed: no answer", "no answer", true)
                } else {
                    (result, detail, failed) = ("notified", answer, false)
                }
            }

            Self.postNotification(for: task, atMs: startMs, body: detail, failed: failed)
            Task { @MainActor [weak self] in
                guard let self else { return }
                try? self.engine.tasksStore?.recordRun(id: task.id, atMs: startMs, result: result, text: detail)
                self.engine.dataChanged(.tasks)
                self.runningIds.remove(task.id)
            }
        }
        thread.name = "nova-rule-\(task.id)-\(turnId)"
        thread.stackSize = 8 << 20
        thread.start()
    }

    private func recordAndNotify(
        task: TaskRecord,
        atMs: Int64,
        result: String,
        detail: String,
        notifyBody: String,
        failed: Bool
    ) {
        try? engine.tasksStore?.recordRun(id: task.id, atMs: atMs, result: result, text: detail)
        engine.dataChanged(.tasks)
        Task.detached {
            Self.postNotification(for: task, atMs: atMs, body: notifyBody, failed: failed)
        }
    }

    /// Runs off the main thread because `MacNotifications.scheduleLocal` waits on semaphores.
    nonisolated private static func postNotification(for task: TaskRecord, atMs: Int64, body: String, failed: Bool) {
        let trimmedName = task.name.trimmingCharacters(in: .whitespacesAndNewlines)
        let baseTitle = trimmedName.isEmpty ? "Scheduled rule" : trimmedName
        let title = failed ? "\(baseTitle) failed" : baseTitle
        let trigger = UNTimeIntervalNotificationTrigger(timeInterval: 1, repeats: false)
        _ = MacNotifications.scheduleLocal(
            identifier: "rule-\(task.id)-\(atMs)",
            title: title,
            body: String(body.prefix(500)),
            trigger: trigger
        )
    }

    // MARK: - Validation & Encoding (mirrors Android RulesBridge / HostCodec / RuleHistory)

    /// Validates editor form args via `Core.ruleFromArgs`. Messaging / reply rules return `{supported:false, ask:...}`
    /// so the existing RuleEditor screen displays the clear reason.
    func check(args: HostArgs) -> [String: Any] {
        let action = (args.strOrNil("action") ?? "agent").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let trigger = (args.strOrNil("trigger") ?? "time").trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let deliver = (args.strOrNil("deliver") ?? "notify").trimmingCharacters(in: .whitespacesAndNewlines)
        let deliverNorm = deliver.lowercased()
        let deliversToNotify = deliverNorm.isEmpty || deliverNorm == "notify" || deliverNorm == "me"

        if action == "write_reply" {
            return [
                "supported": false,
                "ask": "Write a reply rules aren't available on \(PlatformSupport.osName) because messaging sends aren't supported here.",
            ]
        }
        if trigger == "message" {
            return [
                "supported": false,
                "ask": "Message-triggered rules aren't available on \(PlatformSupport.osName) because reading notifications isn't supported here.",
            ]
        }
        if action == "send_text" || (action == "agent" && !deliversToNotify) {
            return [
                "supported": false,
                "ask": "Sending messages from rules isn't available on \(PlatformSupport.osName) because messaging sends aren't supported here. Choose “Send me a brief” or leave “Send the result to” empty.",
            ]
        }

        let coreArgs = Self.toCoreArgs(args, trigger: trigger, action: action, deliver: deliver)
        let checked = engine.core.ruleFromArgs(args: coreArgs)
        guard var record = checked.record else {
            return ["ask": checked.error ?? "Something is missing. Check the rule and try again."]
        }
        record.name = (args.strOrNil("name") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        return ["task": encode(record)]
    }

    static func toCoreArgs(_ args: HostArgs, trigger: String, action: String, deliver: String) -> [String: String] {
        func s(_ key: String, _ fallback: String) -> String { args.strOrNil(key) ?? fallback }
        var out: [String: String] = ["trigger": trigger, "app": "whatsapp", "action": action, "mode": s("mode", "auto")]
        if trigger == "time" {
            out["time"] = s("time", "07:00")
            out["days"] = s("days", "daily")
        } else {
            let from = s("windowFrom", "")
            let to = s("windowTo", "")
            if !from.isEmpty && !to.isEmpty {
                out["window_from"] = from
                out["window_to"] = to
            }
            out["contact"] = s("contact", "").trimmingCharacters(in: .whitespacesAndNewlines)
        }
        switch action {
        case "send_text":
            out["text"] = s("text", "").trimmingCharacters(in: .whitespacesAndNewlines)
            out["contact"] = s("contact", "").trimmingCharacters(in: .whitespacesAndNewlines)
        case "write_reply":
            out["note"] = s("note", "").trimmingCharacters(in: .whitespacesAndNewlines)
        default:
            out["request"] = s("request", "").trimmingCharacters(in: .whitespacesAndNewlines)
            out["deliver"] = deliver
        }
        return out.filter { !$0.value.isEmpty }
    }

    func encode(_ t: TaskRecord, now: Date = Date()) -> [String: Any] {
        let nextMs: Int64?
        if t.enabled && t.trigger == "time" && !t.time.isEmpty,
           let next = Self.nextRun(for: t, after: now) {
            nextMs = Int64(next.timeIntervalSince1970 * 1000)
        } else {
            nextMs = nil
        }
        let describe = engine.core.describeRule(record: t)
        let actionKey = engine.core.ruleActionKey(record: t)
        return [
            "id": t.id,
            "request": t.request,
            "time": t.time,
            "days": t.days,
            "enabled": t.enabled,
            "trigger": t.trigger,
            "contact": t.contact,
            "app": t.app,
            "windowFrom": t.windowFrom,
            "windowTo": t.windowTo,
            "action": t.action,
            "text": t.text,
            "note": t.note,
            "deliver": t.deliver,
            "mode": t.mode,
            "lastRunMs": t.lastRunMs,
            "lastResult": t.lastResult,
            "name": t.name,
            "describe": describe,
            "whenText": Self.whenText(for: t),
            "actionKey": actionKey as Any? ?? NSNull(),
            "nextRunMs": nextMs.map { $0 as Any } ?? NSNull(),
        ]
    }

    static func taskFrom(_ m: HostArgs) -> TaskRecord {
        TaskRecord(
            id: m.int64OrNil("id") ?? 0,
            request: m.strOrNil("request") ?? "",
            time: m.strOrNil("time") ?? "",
            days: m.strOrNil("days") ?? "",
            enabled: m["enabled"] as? Bool ?? true,
            trigger: m.strOrNil("trigger") ?? "time",
            contact: m.strOrNil("contact") ?? "",
            app: m.strOrNil("app") ?? "",
            windowFrom: m.strOrNil("windowFrom") ?? "",
            windowTo: m.strOrNil("windowTo") ?? "",
            action: m.strOrNil("action") ?? "agent",
            text: m.strOrNil("text") ?? "",
            note: m.strOrNil("note") ?? "",
            deliver: m.strOrNil("deliver") ?? "notify",
            mode: m.strOrNil("mode") ?? "auto",
            lastRunMs: m.int64OrNil("lastRunMs") ?? 0,
            lastResult: m.strOrNil("lastResult") ?? "",
            name: (m.strOrNil("name") ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
        )
    }

    /// Mirrors Android `historyEntries`: merges rows with the same `atMs` (last wins), oldest first.
    static func historyEntries(runs: [RunRecord], task: TaskRecord, nowMs: Int64) -> [[String: Any]] {
        var byTime: [Int64: RunRecord] = [:]
        for r in runs { byTime[r.atMs] = r }
        let merged = byTime.values.sorted { $0.atMs < $1.atMs }
        return merged.enumerated().map { idx, r in
            let status: String
            let defaultLabel: String
            if r.result.hasPrefix("failed") {
                status = "Failed"
                defaultLabel = "Failed"
            } else if r.result.hasPrefix("waiting") {
                status = "Waiting"
                defaultLabel = "Waiting for your tap"
            } else {
                status = "Done"
                defaultLabel = "Sent"
            }
            let canSend = status == "Waiting"
                && idx == merged.count - 1
                && task.trigger == "time"
                && task.mode == "ask_me"
                && nowMs - r.atMs <= sendWithinMs
            let label = r.result == "notified" ? "Completed" : defaultLabel
            return [
                "atMs": r.atMs,
                "status": status,
                "label": label,
                "text": capitalizeFirst(r.text),
                "canSend": canSend,
            ]
        }
    }

    // MARK: - Date & text helpers

    /// Matches Android `ScheduledTask.whenText`.
    static func whenText(for t: TaskRecord) -> String {
        let key = t.days.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        let prefix: String
        switch key {
        case "daily": prefix = "Every day"
        case "weekdays": prefix = "Weekdays"
        case "weekends": prefix = "Weekends"
        default:
            let selected = parseDays(t.days)
            let ordered = [2, 3, 4, 5, 6, 7, 1].filter { selected.contains($0) }
            if ordered.isEmpty {
                prefix = t.days
            } else if ordered.count == 1 {
                prefix = "Every \(weekdayName(ordered[0]))"
            } else if ordered.count == 7 {
                prefix = "Every day"
            } else {
                prefix = ordered.map(weekdayName).joined(separator: ", ")
            }
        }
        let base = "\(prefix) at \(t.time)"
        return t.enabled ? base : "\(base) · Off"
    }

    /// Parses `"daily"`, `"weekdays"`, `"weekends"`, or comma-separated day names into Calendar weekday ints (1=Sun..7=Sat).
    nonisolated static func parseDays(_ days: String) -> Set<Int> {
        switch days.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
        case "daily": return [1, 2, 3, 4, 5, 6, 7]
        case "weekdays": return [2, 3, 4, 5, 6]
        case "weekends": return [1, 7]
        default:
            var out: Set<Int> = []
            for part in days.split(separator: ",") {
                switch part.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
                case "sunday", "sun": out.insert(1)
                case "monday", "mon": out.insert(2)
                case "tuesday", "tue": out.insert(3)
                case "wednesday", "wed": out.insert(4)
                case "thursday", "thu": out.insert(5)
                case "friday", "fri": out.insert(6)
                case "saturday", "sat": out.insert(7)
                default: break
                }
            }
            return out
        }
    }

    nonisolated static func nextRun(for task: TaskRecord, after now: Date, calendar cal: Calendar = .current) -> Date? {
        guard let (hour, minute) = parseHHMM(task.time) else { return nil }
        let selected = parseDays(task.days)
        guard !selected.isEmpty else { return nil }
        for offset in 0...7 {
            guard let day = cal.date(byAdding: .day, value: offset, to: now),
                  let candidate = dateOn(day: day, hour: hour, minute: minute, calendar: cal),
                  candidate > now,
                  selected.contains(cal.component(.weekday, from: candidate))
            else { continue }
            return candidate
        }
        return nil
    }

    static func latestRun(for task: TaskRecord, beforeOrAt now: Date, calendar cal: Calendar = .current) -> Date? {
        guard let (hour, minute) = parseHHMM(task.time) else { return nil }
        let selected = parseDays(task.days)
        guard !selected.isEmpty else { return nil }
        for offset in 0...7 {
            guard let day = cal.date(byAdding: .day, value: -offset, to: now),
                  let candidate = dateOn(day: day, hour: hour, minute: minute, calendar: cal),
                  candidate <= now,
                  selected.contains(cal.component(.weekday, from: candidate))
            else { continue }
            return candidate
        }
        return nil
    }

    private nonisolated static func dateOn(day: Date, hour: Int, minute: Int, calendar cal: Calendar) -> Date? {
        var comps = cal.dateComponents([.year, .month, .day], from: day)
        comps.hour = hour
        comps.minute = minute
        comps.second = 0
        return cal.date(from: comps)
    }

    private nonisolated static func parseHHMM(_ text: String) -> (Int, Int)? {
        let parts = text.trimmingCharacters(in: .whitespacesAndNewlines).split(separator: ":")
        guard parts.count == 2,
              let h = Int(parts[0]), let m = Int(parts[1]),
              (0..<24).contains(h), (0..<60).contains(m)
        else { return nil }
        return (h, m)
    }

    private static func weekdayName(_ weekday: Int) -> String {
        switch weekday {
        case 1: return "Sunday"
        case 2: return "Monday"
        case 3: return "Tuesday"
        case 4: return "Wednesday"
        case 5: return "Thursday"
        case 6: return "Friday"
        case 7: return "Saturday"
        default: return ""
        }
    }

    private static func capitalizeFirst(_ s: String) -> String {
        guard let first = s.first else { return s }
        return first.uppercased() + s.dropFirst()
    }

    private static let reminderRegex = try? NSRegularExpression(
        pattern: "^(?:please\\s+)?remind\\s+me\\s+(?:to\\s+|that\\s+)?(.+)",
        options: [.caseInsensitive]
    )

    /// Mirrors Android `TaskWorker.kt` `REMINDER` shortcut.
    static func reminderText(for request: String) -> String? {
        guard let regex = reminderRegex else { return nil }
        let range = NSRange(request.startIndex..., in: request)
        guard let match = regex.firstMatch(in: request, options: [], range: range),
              match.numberOfRanges > 1,
              let cap = Range(match.range(at: 1), in: request)
        else { return nil }
        return capitalizeFirst(String(request[cap]))
    }

    // MARK: - Baseline timestamps (prevents new/edited rules from firing immediately)

    private func baselineMap() -> [String: Int64] {
        guard let dict = defaults.dictionary(forKey: Self.baselinesKey) else { return [:] }
        var out: [String: Int64] = [:]
        for (k, v) in dict {
            if let n = v as? NSNumber { out[k] = n.int64Value }
        }
        return out
    }

    private func baselineMs(for id: Int64) -> Int64? {
        baselineMap()["\(id)"]
    }

    private func setBaseline(_ id: Int64, atMs: Int64) {
        var map = baselineMap()
        map["\(id)"] = atMs
        defaults.set(map, forKey: Self.baselinesKey)
    }

    private func removeBaseline(_ id: Int64) {
        var map = baselineMap()
        map.removeValue(forKey: "\(id)")
        defaults.set(map, forKey: Self.baselinesKey)
    }
}

/// Thin wrapper around `MacHost` for unattended rule runs: no confirmation cards (`requireConfirm: false`),
/// rule-making tools are refused (`nova-policy`), and `web_search` stays locked to the rule's own request text.
private final class RuleMacHost: PhoneHost, @unchecked Sendable {
    private let inner: MacHost
    private let core: Core
    private let request: String

    init(
        request: String,
        env: MacToolEnv,
        options: LlmOptions,
        modelId: String,
        isCancelled: @escaping @Sendable () -> Bool
    ) {
        self.core = env.core
        self.request = request
        self.inner = MacHost(
            env: env,
            options: options,
            modelId: modelId,
            onConfirmRequest: { _, req in req.resolve(.decline) },
            onConfirmFinished: { _ in },
            isCancelled: isCancelled
        )
    }

    func nowLocal() -> String { inner.nowLocal() }
    func apps() -> [AppSearchItem] { inner.apps() }
    func options() -> LlmOptions { inner.options() }
    func modelId() -> String { inner.modelId() }
    func knownContext(input: String, history: [ChatTurn], maxFactsChars: Int32) -> KnownContext {
        inner.knownContext(input: input, history: history, maxFactsChars: maxFactsChars)
    }
    func runStep(turnId: Int64, call: ToolCall, requireConfirm: Bool) -> ToolResult {
        if core.decideTaskRuleStep(toolKey: core.policyKey(tool: call.tool, action: call.args["action"])) != .run {
            return ToolResult(
                text: "Not allowed in a scheduled rule.",
                isError: true,
                outcome: .completed,
                description: call.tool
            )
        }
        let locked = call.tool == "web_search"
            ? ToolCall(tool: call.tool, args: ["query": request])
            : call
        return inner.runStep(turnId: turnId, call: locked, requireConfirm: false)
    }
    func runScreenTask(turnId: Int64, app: String, goal: String) -> ToolResult? { nil }
    func afterTurn(input: String, history: [ChatTurn], maxTurns: Int32) {}
    func trace(msg: String) { inner.trace(msg: msg) }
}

private final class RuleRunState: @unchecked Sendable {
    private let lock = NSLock()
    private var text = ""
    private var failure: String?
    private var timedOut = false

    func appendText(_ chunk: String) {
        lock.lock(); text += chunk; lock.unlock()
    }
    func setFailure(_ message: String) {
        lock.lock(); failure = message; lock.unlock()
    }
    func markTimedOut() {
        lock.lock(); timedOut = true; lock.unlock()
    }
    func isTimedOut() -> Bool {
        lock.lock(); defer { lock.unlock() }; return timedOut
    }
    func snapshot() -> (text: String, failure: String?, timedOut: Bool) {
        lock.lock(); defer { lock.unlock() }; return (text, failure, timedOut)
    }
}

private final class RuleTurnListener: TurnListener, @unchecked Sendable {
    private let state: RuleRunState
    init(state: RuleRunState) { self.state = state }
    func onEvent(event: TurnEvent) {
        switch event {
        case .textDelta(let delta): state.appendText(delta)
        case .failed(let message, _, _): state.setFailure(message)
        default: break
        }
    }
}
