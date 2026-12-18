package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import dev.nova.agent.agent.ParamSpec
import dev.nova.agent.agent.ParamType
import dev.nova.agent.agent.Risk
import dev.nova.agent.core.CoreHolder
import uniffi.nova_ffi.TurnSource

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
        return PreparedStep.Ready(ToolTexts.deleteNoteDesc(id, note.text), needsConfirm = CoreHolder.requiresConfirm(spec.name, source = TurnSource.LOCAL)) {
            if (env.notes.delete(id)) ToolTexts.NOTE_DELETED else ToolTexts.noNote(id)
        }
    }
}
