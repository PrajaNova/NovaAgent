package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import dev.nova.agent.agent.ParamSpec
import dev.nova.agent.agent.ParamType

object Remind : AgentTool {
    override val spec = ToolSpec(
        "remind", "Set a reminder at a date and time.",
        listOf(str("text", "Reminder text"), ParamSpec("at", ParamType.DATETIME, "When, as yyyy-MM-ddTHH:mm local time")),
    )
    override val triggers = words("remind")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val text = call.args.getValue("text")
        val at = LocalDateTime.parse(call.args.getValue("at"))
        if (!at.isAfter(now)) return PreparedStep.Unavailable(ToolTexts.TIME_PASSED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(env.ctx, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
        }
        return PreparedStep.Ready(ToolTexts.remindDesc(text, at), needsConfirm = false) {
            if (env.reminders().schedule(text, at, now)) ToolTexts.remindDone(at) else ToolTexts.TIME_PASSED
        }
    }
}
