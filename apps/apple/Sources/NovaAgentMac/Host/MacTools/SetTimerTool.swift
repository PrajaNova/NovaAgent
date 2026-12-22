import Foundation
import NovaCore
import UserNotifications

struct SetTimerTool: MacTool {
    let name = "set_timer"
    private static let maxSeconds = 86_400

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let secondsStr = call.args["seconds"],
              let seconds = Int(secondsStr.trimmingCharacters(in: .whitespaces)),
              seconds >= 1, seconds <= Self.maxSeconds
        else {
            return .unavailable("Timer duration must be between 1 and \(Self.maxSeconds) seconds.")
        }
        let label = call.args["label"]?.trimmingCharacters(in: .whitespacesAndNewlines)
        let title = (label?.isEmpty == false) ? "Timer: \(label!)" : "Timer finished"
        let formatted = Self.formatDuration(seconds)
        let desc = "Set timer for \(formatted)"
        return .ready(PreparedMacStep(description: desc) {
            let trigger = UNTimeIntervalNotificationTrigger(timeInterval: TimeInterval(seconds), repeats: false)
            if let message = MacNotifications.scheduleLocal(
                identifier: "timer-\(UUID().uuidString)",
                title: title,
                body: "\(formatted) timer is up.",
                trigger: trigger
            ) {
                return ToolResult(text: message, isError: true, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Timer set for \(formatted).", isError: false, outcome: .completed, description: desc)
        })
    }

    static func formatDuration(_ seconds: Int) -> String {
        let h = seconds / 3600
        let m = (seconds % 3600) / 60
        let s = seconds % 60
        var parts: [String] = []
        if h > 0 { parts.append("\(h)h") }
        if m > 0 { parts.append("\(m)m") }
        if s > 0 || parts.isEmpty { parts.append("\(s)s") }
        return parts.joined(separator: " ")
    }
}
