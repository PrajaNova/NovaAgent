package com.prajanova.agent.agent.tools

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import com.prajanova.agent.schedule.ScheduledTask
import java.time.LocalDateTime

/** Repeats a request at a set time; see [com.prajanova.agent.schedule.TaskWorker] for what a run may do. */
object ScheduleTask : AgentTool {
    override val spec = ToolSpec(
        "schedule_task",
        "Do something for the user again and again at a set time, such as a briefing every morning. Only schedules it: don't do it now.",
        listOf(
            str("request", "What to do each time, in the user's words, without the time"),
            ParamSpec("time", ParamType.TIME_HHMM, "24h HH:mm"),
            enumP("days", "Which days", ScheduledTask.DAYS),
        ),
        Risk.CONFIRM,
    )
    override val triggers = Regex(
        "\\b((every|each)\\s+(single\\s+)?(day|morning|afternoon|evening|night|week|mon|tue|wed|thu|fri|sat|sun)\\w*|daily\\b|(on|at)\\s+week(day|end)s)",
        RegexOption.IGNORE_CASE,
    )

    private val CLOCK = Regex("\\bat\\s+\\d{1,2}([:.]\\d{2})?(\\s*([ap]\\.?m\\b\\.?|o'clock))?(\\s+in\\s+the\\s+\\w+)?", RegexOption.IGNORE_CASE)

    /** "every morning at 7 give me my briefing" -> "give me my briefing"; null when [text] isn't a repeating request. */
    fun withoutWhen(text: String): String? {
        if (!triggers.containsMatchIn(text)) return null
        return CLOCK.replaceFirst(triggers.replaceFirst(text, ""), "").replace(Regex("\\s+"), " ").trim(' ', ',', '.').ifEmpty { null }
    }

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val tasks = env.tasks ?: return PreparedStep.Unavailable(ToolTexts.FAILED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(env.ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
        }
        val task = ScheduledTask(
            request = call.args.getValue("request").trim(),
            time = call.args.getValue("time"),
            days = call.args.getValue("days"),
        )
        return PreparedStep.Ready(ToolTexts.scheduleDesc(task), needsConfirm = true) {
            tasks.add(task)
            ToolTexts.scheduled(task)
        }
    }
}
