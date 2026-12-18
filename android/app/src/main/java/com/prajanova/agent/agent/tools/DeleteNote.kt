package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.core.CoreHolder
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
