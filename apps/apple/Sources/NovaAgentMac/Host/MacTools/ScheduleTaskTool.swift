import Foundation
import NovaCore

struct ScheduleTaskTool: MacTool {
    let name = "schedule_task"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let request = call.args["request"]?.trimmingCharacters(in: .whitespacesAndNewlines), !request.isEmpty else {
            return .unavailable("Task request is empty.")
        }
        guard let time = call.args["time"]?.trimmingCharacters(in: .whitespacesAndNewlines), !time.isEmpty else {
            return .unavailable("Task time is empty.")
        }
        guard let days = call.args["days"]?.trimmingCharacters(in: .whitespacesAndNewlines), !days.isEmpty else {
            return .unavailable("Task days is empty.")
        }
        guard let store = env.tasksStore else {
            return .unavailable("Tasks store is unavailable.")
        }
        let desc = "Schedule \"\(request)\" at \(time) (\(days))"
        return .ready(PreparedMacStep(description: desc) {
            do {
                let id = try store.insert(request: request, time: time, days: days, enabled: true)
                let record = TaskRecord(id: id, request: request, time: time, days: days, enabled: true)
                env.onTaskScheduled(record)
                env.onDataChanged(.tasks)
                return ToolResult(
                    text: "Scheduled \"\(request)\" for \(time) (\(days)) while NovaAgent is running.",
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
