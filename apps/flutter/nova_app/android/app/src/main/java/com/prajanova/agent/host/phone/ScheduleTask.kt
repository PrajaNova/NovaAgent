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
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.flow.first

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

private val RULE_NEXT_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("EEE HH:mm", Locale.ENGLISH)
private val RULE_TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

private fun formatNextRun(next: LocalDateTime, now: LocalDateTime): String = when (next.toLocalDate()) {
    now.toLocalDate() -> "today ${next.format(RULE_TIME_FMT)}"
    now.toLocalDate().plusDays(1) -> "tomorrow ${next.format(RULE_TIME_FMT)}"
    else -> next.format(RULE_NEXT_FMT)
}

/** Lists saved scheduled rules with when they run, status, and next run time. */
object ListRules : AgentTool {
    override val spec = CoreHolder.spec("list_rules")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val tasks = env.tasks ?: return PreparedStep.Unavailable(ToolTexts.FAILED)
        return PreparedStep.Ready("List saved rules") {
            val list = tasks.tasks.first()
            if (list.isEmpty()) return@Ready "You don't have any saved rules yet."
            list.joinToString("\n") { t ->
                val next = if (t.enabled && t.isTimed && t.time.isNotEmpty()) {
                    runCatching { formatNextRun(t.nextRun(now), now) }.getOrDefault("")
                } else {
                    ""
                }
                CoreHolder.formatRuleLine(t.toRecord(), next)
            }
        }
    }
}

/** Updates, pauses, or resumes one existing scheduled rule after asking the user. */
object ChangeRule : AgentTool {
    override val spec = CoreHolder.spec("change_rule")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val tasks = env.tasks ?: return PreparedStep.Unavailable(ToolTexts.FAILED)
        val records = tasks.tasks.first().map(ScheduledTask::toRecord)
        val found = CoreHolder.findRule(records, call.args["rule"].orEmpty())
        val existing = found.record ?: return PreparedStep.Unavailable(found.error ?: ToolTexts.FAILED)
        val changed = CoreHolder.changeRule(existing, call.args)
        val nextRecord = changed.record ?: return PreparedStep.Unavailable(changed.error ?: ToolTexts.FAILED)
        val nextTask = ScheduledTask.from(nextRecord)
        if (nextTask.enabled) {
            ScheduleTask.missingAccess(nextTask, notices = env.notices.enabled(), screen = env.screen.enabled())?.let { return it }
        }
        val desc = changed.description ?: nextTask.describe
        val onlyEnabled = nextRecord == existing.copy(enabled = nextRecord.enabled)
        return PreparedStep.Ready(desc) {
            if (onlyEnabled) tasks.setEnabled(nextTask.id, nextTask.enabled) else tasks.update(nextTask)
            "Updated: $desc"
        }
    }
}

/** Deletes one existing scheduled rule and its run history after asking the user. */
object DeleteRule : AgentTool {
    override val spec = CoreHolder.spec("delete_rule")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val tasks = env.tasks ?: return PreparedStep.Unavailable(ToolTexts.FAILED)
        val records = tasks.tasks.first().map(ScheduledTask::toRecord)
        val found = CoreHolder.findRule(records, call.args["rule"].orEmpty())
        val matched = found.record ?: return PreparedStep.Unavailable(found.error ?: ToolTexts.FAILED)
        val desc = CoreHolder.deleteRuleDesc(matched)
        val label = CoreHolder.ruleLabel(matched)
        return PreparedStep.Ready(desc) {
            tasks.delete(matched.id)
            "Deleted $label."
        }
    }
}
