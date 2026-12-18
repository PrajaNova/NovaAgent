package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

object ListNotes : AgentTool {
    private const val MAX_LISTED = 10

    override val spec = CoreHolder.spec("list_notes")
    override val triggers = words("note", "jot", "write down")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep =
        PreparedStep.Ready(ToolTexts.SHOW_NOTES, needsConfirm = false) {
            val list = env.notes.list().take(MAX_LISTED)
            if (list.isEmpty()) ToolTexts.NO_NOTES else list.joinToString("\n") { "#${it.id} ${it.text}" }
        }
}
