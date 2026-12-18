package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

object Note : AgentTool {
    override val spec = CoreHolder.spec("note")
    override val triggers = words("note", "jot", "write down")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val text = call.args.getValue("text")
        return PreparedStep.Ready(ToolTexts.noteDesc(text), needsConfirm = false) {
            env.notes.add(text)
            ToolTexts.NOTE_SAVED
        }
    }
}
