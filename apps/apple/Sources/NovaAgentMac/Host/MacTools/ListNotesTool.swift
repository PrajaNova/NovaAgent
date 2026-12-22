import Foundation
import NovaCore

struct ListNotesTool: MacTool {
    let name = "list_notes"
    private static let maxListed = 10

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let store = env.notesStore else {
            return .unavailable("Notes store is unavailable.")
        }
        let desc = "Show saved notes"
        return .ready(PreparedMacStep(description: desc) {
            do {
                let notes = try store.all().prefix(Self.maxListed)
                if notes.isEmpty {
                    return ToolResult(text: "No saved notes.", isError: false, outcome: .completed, description: desc)
                }
                let text = notes.map { "#\($0.id) \($0.text)" }.joined(separator: "\n")
                return ToolResult(text: text, isError: false, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not read notes: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
