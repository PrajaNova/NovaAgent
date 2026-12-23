package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.host.apptools.notifications.NOTIFICATION_ACCESS_PERMISSION
import java.time.LocalDateTime

/** Repeats a request at a set time; see [com.prajanova.agent.platform.schedule.TaskWorker] for what a run may do. */
object ScheduleTask : AgentTool {
    override val spec = CoreHolder.spec("schedule_task")
    private val SCHEDULE = Regex(
        "\\b((every|each)\\s+(single\\s+)?(day|morning|afternoon|evening|night|week|mon|tue|wed|thu|fri|sat|sun)\\w*|daily\\b|(on|at)\\s+week(day|end)s)",
        RegexOption.IGNORE_CASE,
    )

    private val CLOCK = Regex("\\bat\\s+\\d{1,2}([:.]\\d{2})?(\\s*([ap]\\.?m\\b\\.?|o'clock))?(\\s+in\\s+the\\s+\\w+)?", RegexOption.IGNORE_CASE)

    /** "every morning at 7 give me my briefing" -> "give me my briefing"; null when [text] isn't a repeating request. */
    fun withoutWhen(text: String): String? {
        if (!SCHEDULE.containsMatchIn(text)) return null
        return CLOCK.replaceFirst(SCHEDULE.replaceFirst(text, ""), "").replace(Regex("\\s+"), " ").trim(' ', ',', '.').ifEmpty { null }
    }

    /** A checked rule, or the one short question to ask the user instead. */
    sealed interface Check
    data class Checked(val task: ScheduledTask) : Check
    data class Ask(val question: String) : Check

    /** Checks [args] in the Rust core. */
    fun check(args: Map<String, String>): Check {
        val result = CoreHolder.ruleFromArgs(args)
        val record = result.record ?: return Ask(result.error ?: ToolTexts.FAILED)
        return Checked(ScheduledTask.from(record))
    }

    /** What the phone must allow before [task] can ever run: notification access to see and answer messages, the
     *  accessibility service to send on WhatsApp. Null when nothing is missing. */
    fun missingAccess(task: ScheduledTask, notices: Boolean, screen: Boolean): PreparedStep.Unavailable? = when {
        !task.isTimed && !notices -> PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        task.actionKey == "whatsapp.send" && !screen -> needAccessibility()
        else -> null
    }

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val tasks = env.tasks ?: return PreparedStep.Unavailable(ToolTexts.FAILED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(env.ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATIONS, Manifest.permission.POST_NOTIFICATIONS)
        }
        val task = when (val checked = check(call.args)) {
            is Ask -> return PreparedStep.Unavailable(checked.question)
            is Checked -> checked.task
        }
        missingAccess(task, notices = env.notices.enabled(), screen = env.screen.enabled())?.let { return it }
        return PreparedStep.Ready(ToolTexts.scheduleDesc(task)) {
            tasks.add(task)
            ToolTexts.scheduled(task)
        }
    }
}
