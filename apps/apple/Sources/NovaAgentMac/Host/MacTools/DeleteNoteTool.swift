import Foundation
import NovaCore

struct DeleteNoteTool: MacTool {
    let name = "delete_note"

    func prepare(call: ToolCall, env: MacToolEnv, now: Date) -> MacToolPreparation {
        guard let idStr = call.args["id"], let id = Int64(idStr.trimmingCharacters(in: .whitespaces)) else {
            return .unavailable("Invalid note id.")
        }
        guard let store = env.notesStore else {
            return .unavailable("Notes store is unavailable.")
        }
        let notes = (try? store.all()) ?? []
        guard let note = notes.first(where: { $0.id == id }) else {
            return .unavailable("No note found with id #\(id).")
        }
        let desc = "Delete note #\(id): \(note.text.prefix(80))"
        return .ready(PreparedMacStep(description: desc) {
            do {
                let deleted = try store.delete(id: id)
                env.onDataChanged(.notes)
                if deleted > 0 {
                    return ToolResult(text: "Deleted note #\(id).", isError: false, outcome: .completed, description: desc)
                }
                return ToolResult(text: "No note found with id #\(id).", isError: true, outcome: .completed, description: desc)
            } catch {
                return ToolResult(text: "Could not delete note: \(error)", isError: true, outcome: .completed, description: desc)
            }
        })
    }
}
