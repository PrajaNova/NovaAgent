import Foundation
import NovaCore

/// Saves a timed brief while NovaAgent runs. Sends and message rules are Android only for now.
struct ScheduleTaskTool: MacTool {
    let name = "schedule_task"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        let check = env.core.ruleFromArgs(args: call.args)
        if let error = check.error { return .unavailable(error) }
        guard let record = check.record else { return .unavailable("I couldn't save that.") }
        guard record.trigger == "time", record.action == "agent", record.deliver == "notify", record.mode == "auto" else {
            return .unavailable("On the Mac, only timed briefs can be scheduled for now.")
        }
        guard let store = env.tasksStore else {
            return .unavailable("Tasks store is unavailable.")
        }
        let desc = env.core.describeRule(record: record)
        return .ready(PreparedMacStep(description: desc) {
            do {
                var saved = record
                saved.id = try store.insert(record: record)
                env.onTaskScheduled(saved)
                env.onDataChanged(.tasks)
                return ToolResult(
                    text: "Scheduled: \(desc), while NovaAgent is running.",
                    isError: false,
                    outcome: .completed,
                    description: desc
                )
            } catch {
                return ToolResult(text: "Could not schedule task: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
