package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import kotlinx.coroutines.withContext

object DeviceInfoTool : AgentTool {
    override val spec = ToolSpec("device_info", "Battery, charging, temperature, free storage and Android version.", emptyList())
    override val triggers = words("battery", "storage", "space", "charg", "temperature", "android version", "phone")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep =
        PreparedStep.Ready(ToolTexts.DEVICE_INFO, needsConfirm = false) {
            withContext(env.io) { env.device.snapshot().describe() }
        }
}
