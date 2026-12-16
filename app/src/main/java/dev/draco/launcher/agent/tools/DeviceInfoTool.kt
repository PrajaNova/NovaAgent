package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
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
