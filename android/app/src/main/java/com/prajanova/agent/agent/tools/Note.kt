package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Note : AgentTool {
    override val spec = ToolSpec("note", "Save a note.", listOf(str("text", "Note text")))
    override val triggers = words("note", "jot", "write down")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val text = call.args.getValue("text")
        return PreparedStep.Ready(ToolTexts.noteDesc(text), needsConfirm = false) {
            env.notes.add(text)
            ToolTexts.NOTE_SAVED
        }
    }
}
