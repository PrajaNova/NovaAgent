package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.provider.AlarmClock
import java.time.LocalTime

object SetAlarm : AgentTool {
    override val spec = CoreHolder.spec("set_alarm")
    override val triggers = words("alarm", "wake")
    override val core = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val text = call.args.getValue("time")
        val time = LocalTime.parse(text)
        val intent = Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, time.hour)
            .putExtra(AlarmClock.EXTRA_MINUTES, time.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        call.args["label"]?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        return env.intentStep(intent, ToolTexts.alarmDesc(text), ToolTexts.alarmDone(text))
    }
}
