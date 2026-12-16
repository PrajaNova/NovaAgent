package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime

object ListNotes : AgentTool {
    private const val MAX_LISTED = 10

    override val spec = ToolSpec("list_notes", "Show saved notes.", emptyList())
    override val triggers = words("note", "jot", "write down")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep =
        PreparedStep.Ready(ToolTexts.SHOW_NOTES, needsConfirm = false) {
            val list = env.notes.list().take(MAX_LISTED)
            if (list.isEmpty()) ToolTexts.NO_NOTES else list.joinToString("\n") { "#${it.id} ${it.text}" }
        }
}
