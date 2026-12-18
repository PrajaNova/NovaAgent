package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import com.prajanova.agent.agent.Risk
import kotlinx.coroutines.withContext

/** Always a confirm card; Shizuku if granted, else the settings page. Never asks Shizuku without a tap. */
object ToggleTool : AgentTool {
    override val spec = ToolSpec(
        "toggle", "Turn a phone setting on or off.",
        listOf(
            enumP("setting", "Setting", TOGGLE_SETTINGS),
            enumP("on", "true to turn on, false to turn off", listOf("true", "false")),
        ),
        Risk.CONFIRM,
    )
    override val triggers = words("wifi", "wi-fi", "bluetooth", "dark", "mobile data", "data", "airplane", "hotspot", "rotat", "turn on", "turn off", "switch")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val setting = call.args.getValue("setting")
        val on = call.args.getValue("on") == "true"
        val label = toggleLabel(setting)
        return when (env.shizuku.state()) {
            ShizukuState.READY -> PreparedStep.Ready(ToolTexts.toggleDesc(label, on), needsConfirm = true) {
                val ok = withContext(env.io) { env.shizuku.run(toggleCommand(setting, on)) }
                if (ok) ToolTexts.toggleDone(label, on) else ToolTexts.toggleFailed(label)
            }
            ShizukuState.NOT_GRANTED -> PreparedStep.Unavailable(ToolTexts.shizukuNotGranted(label), SHIZUKU_PERMISSION)
            ShizukuState.UNAVAILABLE -> env.intentStep(
                toggleSettingsIntent(setting),
                ToolTexts.toggleSettingsDesc(label, on),
                ToolTexts.toggleSettingsDone(label, on),
                needsConfirm = true,
            )
        }
    }
}
