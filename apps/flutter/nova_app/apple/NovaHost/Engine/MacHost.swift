import Foundation

enum ConfirmAnswer: Sendable {
    case allow
    case decline
    case timedOut
}

/// Thread-safe bridge for a tool confirmation card shown on `@MainActor` while `runStep` waits off the main thread.
final class PendingConfirm: Identifiable, @unchecked Sendable {
    let id = UUID()
    let toolName: String
    let description: String
    let args: [(key: String, value: String)]
    /// The exact call the card approves (for ✓✓ always allow).
    let call: ToolCall
    /// The turn whose card this is (set when the card shows).
    var turnId: Int64 = 0

    private let lock = NSLock()
    private let semaphore = DispatchSemaphore(value: 0)
    private var answer: ConfirmAnswer?

    init(call: ToolCall, description: String) {
        self.call = call
        self.toolName = call.tool
        let args = call.args
        self.description = description
        self.args = args.sorted { $0.key < $1.key }.map { ($0.key, $0.value) }
    }

    func resolve(_ value: ConfirmAnswer) {
        lock.lock()
        let alreadySet = answer != nil
        if !alreadySet {
            answer = value
        }
        lock.unlock()
        if !alreadySet {
            semaphore.signal()
        }
    }

    func wait(timeoutSeconds: TimeInterval = 120) -> ConfirmAnswer {
        if semaphore.wait(timeout: .now() + timeoutSeconds) == .timedOut {
            resolve(.timedOut)
        }
        lock.lock()
        defer { lock.unlock() }
        return answer ?? .timedOut
    }
}

enum MacMemoryContext {
    private static let healthPattern = try? NSRegularExpression(
        pattern: "\\b(allerg|intoleran|diabet|asthma|coeliac|celiac|epilep|pregnan|medic|vegan|vegetarian|halal|kosher)",
        options: [.caseInsensitive]
    )
    private static let relativePattern = try? NSRegularExpression(
        pattern: "\\b(today|tonight|tomorrow|yesterday|now|next|this|last|ago|soon|monday|tuesday|wednesday|thursday|friday|saturday|sunday)\\b",
        options: [.caseInsensitive]
    )
    private static let commonSeed = "user i me my is are was the a an to of in at on and for it what when where which who how do does about forget remember saved memory that this you your"

    static func topicStems(_ text: String, core: Core) -> Set<String> {
        let common = Set(core.factStems(text: commonSeed))
        return Set(core.factStems(text: text)).subtracting(common)
    }

    static func overlap(record: MemoryRecord, asked: Set<String>, core: Core) -> Int {
        let combined = topicStems(record.key.replacingOccurrences(of: "_", with: " "), core: core)
            .union(topicStems(record.text, core: core))
        return combined.filter { asked.contains($0) }.count
    }

    /// Facts for the prompt: all while they fit in `maxChars`, else health facts, then the newest.
    /// The pick never depends on the message, so the system prompt stays the same every turn.
    static func facts(from store: MemoryStore?, maxChars: Int) -> String {
        guard let store, let records = try? store.all() else { return "" }
        return facts(records: records, maxChars: maxChars)
    }

    static func facts(records: [MemoryRecord], maxChars: Int) -> String {
        guard maxChars > 0, !records.isEmpty else { return "" }
        let sorted = records
            .map { (record: $0, isHealth: matches(healthPattern, $0.text)) }
            .sorted { a, b in
                if a.isHealth != b.isHealth { return a.isHealth && !b.isHealth }
                return a.record.updatedAt > b.record.updatedAt
            }

        var remaining = maxChars
        var kept: [(key: String, line: String)] = []
        for entry in sorted {
            let line = "- \(entry.record.text)\(saidOn(entry.record))"
            if line.count < remaining {
                remaining -= line.count + 1
                kept.append((entry.record.key, line))
            }
        }
        return kept.sorted { $0.key < $1.key }.map(\.line).joined(separator: "\n")
    }

    private static func saidOn(_ record: MemoryRecord) -> String {
        guard matches(relativePattern, record.text) else { return "" }
        let date = Date(timeIntervalSince1970: Double(record.updatedAt) / 1000.0)
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US")
        f.dateFormat = "EEE d MMM yyyy"
        return " (said on \(f.string(from: date)))"
    }

    private static func matches(_ regex: NSRegularExpression?, _ text: String) -> Bool {
        guard let regex else { return false }
        let range = NSRange(text.startIndex..., in: text)
        return regex.firstMatch(in: text, options: [], range: range) != nil
    }
}

final class MacHost: PhoneHost, @unchecked Sendable {
    static let hostedContextTokens: Int32 = 32_000

    private let env: MacToolEnv
    private let activeOptions: LlmOptions
    private let activeModelId: String
    private let onConfirmRequest: @Sendable (Int64, PendingConfirm) -> Void
    private let onConfirmFinished: @Sendable (UUID) -> Void
    private let onCancelCheck: @Sendable () -> Bool
    private let onTrace: @Sendable (String) -> Void

    init(
        env: MacToolEnv,
        options: LlmOptions,
        modelId: String,
        onConfirmRequest: @escaping @Sendable (Int64, PendingConfirm) -> Void,
        onConfirmFinished: @escaping @Sendable (UUID) -> Void,
        isCancelled: @escaping @Sendable () -> Bool,
        onTrace: @escaping @Sendable (String) -> Void = { _ in }
    ) {
        self.env = env
        self.activeOptions = options
        self.activeModelId = modelId
        self.onConfirmRequest = onConfirmRequest
        self.onConfirmFinished = onConfirmFinished
        self.onCancelCheck = isCancelled
        self.onTrace = onTrace
    }

    func nowLocal() -> String {
        MacDateParsing.formatLocalISO(Date())
    }

    func apps() -> [AppSearchItem] {
        MacTools.installedApps()
    }

    func options() -> LlmOptions {
        activeOptions
    }

    func modelId() -> String {
        activeModelId
    }

    func knownContext(input: String, history: [ChatTurn], maxFactsChars: Int32) -> KnownContext {
        let factsText = MacMemoryContext.facts(from: env.memoryStore, maxChars: Int(maxFactsChars))
        return KnownContext(facts: factsText, summary: "", unsummarised: history, frontApp: "")
    }

    func runStep(turnId: Int64, call: ToolCall, requireConfirm: Bool) -> ToolResult {
        if onCancelCheck() {
            return ToolResult(text: "Cancelled by user.", isError: true, outcome: .declined, description: nil)
        }
        guard let tool = MacTools.byName[call.tool] else {
            return ToolResult(
                text: "Tool \"\(call.tool)\" is not available on macOS.",
                isError: true,
                outcome: .completed,
                description: call.tool
            )
        }
        switch tool.prepare(call: call, env: env, now: Date()) {
        case .unavailable(let reason):
            return ToolResult(text: reason, isError: true, outcome: .completed, description: call.tool)
        case .ready(let step):
            if requireConfirm {
                let request = PendingConfirm(call: call, description: step.description)
                onConfirmRequest(turnId, request)
                let answer = request.wait()
                onConfirmFinished(request.id)
                switch answer {
                case .allow:
                    break
                case .decline:
                    return ToolResult(
                        text: "Cancelled by user.",
                        isError: true,
                        outcome: .declined,
                        description: step.description
                    )
                case .timedOut:
                    return ToolResult(
                        text: "Confirmation timed out.",
                        isError: true,
                        outcome: .timedOut,
                        description: step.description
                    )
                }
            }
            if onCancelCheck() {
                return ToolResult(
                    text: "Cancelled by user.",
                    isError: true,
                    outcome: .declined,
                    description: step.description
                )
            }
            return step.run()
        }
    }

    func runScreenTask(turnId: Int64, app: String, goal: String) -> ToolResult? {
        nil
    }

    func afterTurn(input: String, history: [ChatTurn], maxTurns: Int32) {
        // Best-effort fact learning is skipped here when no background LLM slot lease is held;
        // explicit `forget` and MemoryStore reads still work identically.
    }

    func trace(msg: String) {
        onTrace(msg)
    }
}
