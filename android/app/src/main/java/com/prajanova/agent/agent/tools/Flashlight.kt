package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime

object Flashlight : AgentTool {
    override val spec = ToolSpec("flashlight", "Turn the flashlight on or off.", listOf(enumP("state", "Flashlight state", listOf("on", "off"))))
    override val triggers = words("flashlight", "torch", "light")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val on = call.args.getValue("state") == "on"
        return PreparedStep.Ready(ToolTexts.torch(on), needsConfirm = false) {
            if (env.system.setTorch(on)) ToolTexts.torch(on) else ToolTexts.TORCH_FAILED
        }
    }
}
