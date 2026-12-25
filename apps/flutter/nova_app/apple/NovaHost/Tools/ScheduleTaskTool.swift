import Foundation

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

private func formatNextRun(_ date: Date, now: Date) -> String {
    let cal = Calendar.current
    let days = cal.dateComponents([.day], from: cal.startOfDay(for: now), to: cal.startOfDay(for: date)).day
    let f = DateFormatter()
    f.locale = Locale(identifier: "en_US")
    f.timeZone = .current
    switch days {
    case 0:
        f.dateFormat = "HH:mm"
        return "today \(f.string(from: date))"
    case 1:
        f.dateFormat = "HH:mm"
        return "tomorrow \(f.string(from: date))"
    default:
        f.dateFormat = "EEE HH:mm"
        return f.string(from: date)
    }
}

/// Lists saved scheduled rules with when they run, status, and next run time.
struct ListRulesTool: MacTool {
    let name = "list_rules"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let store = env.tasksStore else {
            return .unavailable("Tasks store is unavailable.")
        }
        return .ready(PreparedMacStep(description: "List saved rules") {
            do {
                let records = try store.all()
                if records.isEmpty {
                    return ToolResult(text: "You don't have any saved rules yet.", isError: false, outcome: .completed, description: "List saved rules")
                }
                let lines = records.map { r in
                    let next: String
                    if r.enabled, r.trigger == "time", let date = RulesScheduler.nextRun(for: r, after: now) {
                        next = formatNextRun(date, now: now)
                    } else {
                        next = ""
                    }
                    return env.core.formatRuleLine(record: r, nextRun: next)
                }
                return ToolResult(text: lines.joined(separator: "\n"), isError: false, outcome: .completed, description: "List saved rules")
            } catch {
                return ToolResult(text: "Could not list rules: \(error)", isError: true, outcome: .completed, description: "List saved rules")
            }
        })
    }
}

/// Updates, pauses, or resumes one existing scheduled rule after asking the user.
struct ChangeRuleTool: MacTool {
    let name = "change_rule"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let store = env.tasksStore else {
            return .unavailable("Tasks store is unavailable.")
        }
        let records: [TaskRecord]
        do {
            records = try store.all()
        } catch {
            return .unavailable("Could not read rules: \(error)")
        }
        let found = env.core.findRule(records: records, query: call.args["rule"] ?? "")
        guard let existing = found.record else {
            return .unavailable(found.error ?? "I couldn't find that rule.")
        }
        let changed = env.core.changeRule(existing: existing, args: call.args)
        guard let next = changed.record else {
            return .unavailable(changed.error ?? "I couldn't change that rule.")
        }
        let onlyEnabled =
            next.trigger == existing.trigger &&
            next.time == existing.time &&
            next.days == existing.days &&
            next.contact == existing.contact &&
            next.app == existing.app &&
            next.windowFrom == existing.windowFrom &&
            next.windowTo == existing.windowTo &&
            next.action == existing.action &&
            next.text == existing.text &&
            next.note == existing.note &&
            next.request == existing.request &&
            next.deliver == existing.deliver &&
            next.mode == existing.mode
        if !onlyEnabled && !(next.trigger == "time" && next.action == "agent" && next.deliver == "notify" && next.mode == "auto") {
            return .unavailable("On the Mac, only timed briefs can be scheduled for now.")
        }
        let desc = changed.description ?? env.core.describeRule(record: next)
        let resetBaseline = existing.time != next.time || existing.days != next.days || (!existing.enabled && next.enabled)
        return .ready(PreparedMacStep(description: desc) {
            do {
                if onlyEnabled {
                    try store.setEnabled(id: next.id, enabled: next.enabled)
                } else {
                    try store.update(record: next)
                }
                env.onTaskUpdated(next, resetBaseline)
                env.onDataChanged(.tasks)
                return ToolResult(text: "Updated: \(desc)", isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not update rule: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}

/// Deletes one existing scheduled rule and its history after asking the user.
struct DeleteRuleTool: MacTool {
    let name = "delete_rule"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let store = env.tasksStore else {
            return .unavailable("Tasks store is unavailable.")
        }
        let records: [TaskRecord]
        do {
            records = try store.all()
        } catch {
            return .unavailable("Could not read rules: \(error)")
        }
        let found = env.core.findRule(records: records, query: call.args["rule"] ?? "")
        guard let matched = found.record else {
            return .unavailable(found.error ?? "I couldn't find that rule.")
        }
        let desc = env.core.deleteRuleDesc(record: matched)
        let label = env.core.ruleLabel(record: matched)
        return .ready(PreparedMacStep(description: desc) {
            do {
                _ = try store.delete(id: matched.id)
                env.onTaskDeleted(matched.id)
                env.onDataChanged(.tasks)
                return ToolResult(text: "Deleted \(label).", isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not delete rule: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
