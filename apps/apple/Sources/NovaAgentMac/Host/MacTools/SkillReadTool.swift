import Foundation
import NovaCore

struct SkillReadTool: MacTool {
    let name = "skill_read"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let id = call.args["id"]?.trimmingCharacters(in: .whitespacesAndNewlines), !id.isEmpty else {
            return .unavailable("Skill id is empty.")
        }
        guard let skill = env.skillsById[id] else {
            return .unavailable("No skill found with id \"\(id)\".")
        }
        let desc = "Read skill \(skill.name)"
        return .ready(PreparedMacStep(description: desc) {
            let text = "# \(skill.name)\nTools: \(skill.tools.joined(separator: ", "))\n\n\(skill.body)"
            return ToolResult(text: text, isError: false, outcome: .completed, description: desc)
        })
    }
}
