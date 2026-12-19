package com.prajanova.agent.host.phone

import android.media.AudioManager
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime
import kotlinx.coroutines.withContext

/** Always a confirm card; direct Android APIs for DND/rotation/ringer, Shizuku for radio/dark mode. */
object ToggleTool : AgentTool {
    override val spec = CoreHolder.spec("toggle")
    override val triggers = words(
        "wifi", "wi-fi", "bluetooth", "dark", "mobile data", "data",
        "airplane", "hotspot", "rotat", "do not disturb", "dnd", "silent", "vibrat",
        "turn on", "turn off", "switch",
    )

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val setting = call.args.getValue("setting")
        val on = call.args.getValue("on") == "true"
        val label = toggleLabel(setting)

        directStep(setting, on, label, env)?.let { return it }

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

    private fun directStep(setting: String, on: Boolean, label: String, env: ToolEnv): PreparedStep? = when (setting) {
        "rotation" -> if (!env.system.canWriteSettings()) {
            PreparedStep.Unavailable(ToolTexts.NEED_WRITE_SETTINGS, WRITE_SETTINGS_GRANT)
        } else {
            directReady(label, on) { env.system.setAutoRotate(on) }
        }
        "dnd" -> dndReady(label, on, env) { env.system.setDnd(on) }
        "silent" -> dndReady(label, on, env) {
            env.system.setRinger(if (on) AudioManager.RINGER_MODE_SILENT else AudioManager.RINGER_MODE_NORMAL)
        }
        "vibrate" -> dndReady(label, on, env) {
            env.system.setRinger(if (on) AudioManager.RINGER_MODE_VIBRATE else AudioManager.RINGER_MODE_NORMAL)
        }
        else -> null
    }

    private fun dndReady(label: String, on: Boolean, env: ToolEnv, apply: () -> Boolean): PreparedStep =
        if (!env.system.hasDndAccess()) {
            PreparedStep.Unavailable(ToolTexts.NEED_DND_ACCESS, DND_ACCESS_GRANT)
        } else {
            directReady(label, on, apply)
        }

    private fun directReady(label: String, on: Boolean, apply: () -> Boolean): PreparedStep =
        PreparedStep.Ready(ToolTexts.toggleDesc(label, on), needsConfirm = true) {
            if (apply()) ToolTexts.toggleDone(label, on) else ToolTexts.toggleFailed(label)
        }
}
