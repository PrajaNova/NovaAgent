import Foundation
import NovaCore

struct ForgetTool: MacTool {
    let name = "forget"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let what = call.args["what"]?.trimmingCharacters(in: .whitespacesAndNewlines), !what.isEmpty else {
            return .unavailable("Missing what to forget.")
        }
        guard let store = env.memoryStore else {
            return .unavailable("Memory store is unavailable.")
        }
        let memories = (try? store.all()) ?? []
        let asked = MacMemoryContext.topicStems(what, core: env.core)
        guard let match = memories
            .map({ ($0, MacMemoryContext.overlap(record: $0, asked: asked, core: env.core)) })
            .filter({ $0.1 > 0 })
            .max(by: { $0.1 < $1.1 })?.0
        else {
            return .unavailable("I don't have a memory matching \"\(what)\".")
        }
        let desc = "Forget: \(match.text)"
        return .ready(PreparedMacStep(description: desc) {
            do {
                _ = try store.delete(key: match.key)
                env.onDataChanged(.memory)
                return ToolResult(text: "Forgotten.", isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not forget memory: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
