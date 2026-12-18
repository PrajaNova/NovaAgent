package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat

object Remind : AgentTool {
    override val spec = CoreHolder.spec("remind")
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
