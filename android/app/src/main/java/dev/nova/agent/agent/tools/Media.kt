package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Media : AgentTool {
    override val spec = ToolSpec(
        "media", "Control media playback.",
        listOf(enumP("action", "Playback action", listOf("play", "pause", "next", "previous"))),
    )
    override val triggers = words("play", "pause", "music", "song", "track", "skip", "next", "previous", "resume")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args.getValue("action")
        return PreparedStep.Ready(ToolTexts.media(action), needsConfirm = false) {
            env.system.mediaKey(action)
            ToolTexts.media(action)
        }
    }
}
