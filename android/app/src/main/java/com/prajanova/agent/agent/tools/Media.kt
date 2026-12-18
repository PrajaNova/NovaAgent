package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Media : AgentTool {
    override val spec = CoreHolder.spec("media")
    override val triggers = words("play", "pause", "music", "song", "track", "skip", "next", "previous", "resume")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args.getValue("action")
        return PreparedStep.Ready(ToolTexts.media(action), needsConfirm = false) {
            env.system.mediaKey(action)
            ToolTexts.media(action)
        }
    }
}
