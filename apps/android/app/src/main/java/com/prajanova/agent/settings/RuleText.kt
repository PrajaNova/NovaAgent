package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** How a run ended, for its icon: done (teal check), waiting for the user's tap (hourglass), or failed. */
enum class RunStatus(val label: String) {
    Done("Sent"),
    Waiting("Waiting for your tap"),
    Failed("Failed"),
    ;

    companion object {
        fun of(result: String): RunStatus = when {
            result.startsWith("failed") -> Failed
            result.startsWith("waiting") -> Waiting
            else -> Done
        }
    }
}

/** The words of the Schedule screens (Stitch 28, 55, 70) for a rule and its runs. */
object RuleText {
    private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
    private val DAY = DateTimeFormatter.ofPattern("EEE", Locale.ENGLISH)

    private fun app(name: String) = if (name.isEmpty() || name == "whatsapp") "WhatsApp" else name

    /** What the rule does: "Send Mom: “Goodnight”", "Write a reply: …", or the agent's request. */
    fun title(t: ScheduledTask): String = when {
        t.action == "send_text" && !t.isTimed -> "Reply: “${t.text}”"
        t.action == "send_text" -> "Send ${t.contact}: “${t.text}”"
        t.action == "write_reply" -> "Write a reply: ${t.note}"
        else -> t.request
    }

    /** When it runs and where it goes: "Every day at 22:00 · WhatsApp", "When Mom messages · 22:00–08:00". */
    fun subtitle(t: ScheduledTask): String {
        val start = if (t.isTimed) t.copy(enabled = true).whenText else "When ${t.contact} messages"
        val where = when {
            t.mode == "ask_me" -> "Ask me first"
            !t.isTimed -> if (t.windowFrom.isEmpty()) null else "${t.windowFrom}–${t.windowTo}"
            t.action == "agent" && t.deliver == "notify" -> "Notification"
            t.action == "agent" -> "WhatsApp ${t.deliver}"
            else -> app(t.app)
        }
        return listOfNotNull(start, where).joinToString(" · ")
    }

    /** "Last run: Yesterday 22:00 · Sent", or null before the first run. */
    fun lastRun(t: ScheduledTask, now: LocalDateTime): String? {
        if (t.lastRunMs <= 0 || t.lastResult.isEmpty()) return null
        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(t.lastRunMs), ZoneId.systemDefault())
        val days = ChronoUnit.DAYS.between(at.toLocalDate(), now.toLocalDate())
        val whenText = when (days) {
            0L -> "Today ${at.format(HHMM)}"
            1L -> "Yesterday ${at.format(HHMM)}"
            else -> "$days days ago"
        }
        val status = RunStatus.of(t.lastResult)
        val label = if (status == RunStatus.Done && t.lastResult == "notified") "Completed" else status.label
        return "Last run: $whenText · $label"
    }

    /** A history entry's header: "Mon · 22:00". */
    fun runHeader(atMs: Long): String {
        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(atMs), ZoneId.systemDefault())
        return "${at.format(DAY)} · ${at.format(HHMM)}"
    }
}
