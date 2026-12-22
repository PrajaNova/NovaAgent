import Foundation
import NovaCore

struct NoteTool: MacTool {
    let name = "note"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let text = call.args["text"]?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else {
            return .unavailable("Note text is empty.")
        }
        guard let store = env.notesStore else {
            return .unavailable("Notes store is unavailable.")
        }
        let desc = "Save note: \(text.prefix(80))"
        return .ready(PreparedMacStep(description: desc) {
            let ms = Int64(now.timeIntervalSince1970 * 1000)
            do {
                _ = try store.insert(text: text, createdAt: ms)
                env.onDataChanged(.notes)
                return ToolResult(text: "Saved note.", isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not save note: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
