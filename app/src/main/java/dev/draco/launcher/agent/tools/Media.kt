package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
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
