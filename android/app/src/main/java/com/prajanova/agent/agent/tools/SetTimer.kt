package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.provider.AlarmClock
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType

object SetTimer : AgentTool {
    private const val MAX_SECONDS = 86_400

    override val spec = ToolSpec(
        "set_timer", "Start a countdown timer.",
        listOf(ParamSpec("seconds", ParamType.INT, "Duration in seconds"), str("label", "Timer label", false)),
    )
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
