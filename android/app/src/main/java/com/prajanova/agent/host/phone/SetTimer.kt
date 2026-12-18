package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime
import android.content.Intent
import android.provider.AlarmClock

object SetTimer : AgentTool {
    private const val MAX_SECONDS = 86_400

    override val spec = CoreHolder.spec("set_timer")
    override val triggers = words("timer", "countdown")
    override val core = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val seconds = call.args.getValue("seconds").toInt()
        if (seconds !in 1..MAX_SECONDS) return PreparedStep.Unavailable(ToolTexts.TIMER_RANGE)
        val intent = Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
        call.args["label"]?.let { intent.putExtra(AlarmClock.EXTRA_MESSAGE, it) }
        return env.intentStep(intent, ToolTexts.timerDesc(seconds), ToolTexts.timerDone(seconds))
    }
}
