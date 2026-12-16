package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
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
