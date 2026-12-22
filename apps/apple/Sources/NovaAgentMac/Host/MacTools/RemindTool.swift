import Foundation
import NovaCore
import UserNotifications

struct RemindTool: MacTool {
    let name = "remind"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let text = call.args["text"]?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
            return .unavailable("Reminder text is empty.")
        }
        guard let atRaw = call.args["at"], let at = MacDateParsing.parseLocalDateTime(atRaw) else {
            return .unavailable("Could not understand the reminder time.")
        }
        guard at > now else {
            return .unavailable("That time has already passed.")
        }
        let whenText = MacDateParsing.formatShort(at)
        let desc = "Remind \"\(text)\" at \(whenText)"
        return .ready(PreparedMacStep(description: desc) {
            let comps = Calendar.current.dateComponents([.year, .month, .day, .hour, .minute, .second], from: at)
            let trigger = UNCalendarNotificationTrigger(dateMatching: comps, repeats: false)
            if let message = MacNotifications.scheduleLocal(
                identifier: "remind-\(UUID().uuidString)",
                title: "Reminder",
                body: text,
                trigger: trigger
            ) {
                return ToolResult(text: message, isError: true, outcome: .completed, description: desc)
            }
            return ToolResult(text: "Reminder set for \(whenText).", isError: false, outcome: .completed, description: desc)
        })
    }
}
