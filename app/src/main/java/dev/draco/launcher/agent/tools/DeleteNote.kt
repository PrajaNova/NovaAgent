package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime
import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.Risk

object DeleteNote : AgentTool {
    override val spec = ToolSpec(
        "delete_note", "Delete a saved note by id.",
        listOf(ParamSpec("id", ParamType.INT, "Note id")),
        Risk.CONFIRM,
    )
    override val triggers = words("note", "jot", "write down")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val id = call.args.getValue("id").toLong()
        val note = env.notes.list().firstOrNull { it.id == id } ?: return PreparedStep.Unavailable(ToolTexts.noNote(id))
        return PreparedStep.Ready(ToolTexts.deleteNoteDesc(id, note.text), needsConfirm = spec.risk == Risk.CONFIRM) {
            if (env.notes.delete(id)) ToolTexts.NOTE_DELETED else ToolTexts.noNote(id)
        }
    }
}
