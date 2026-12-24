package com.prajanova.agent.core

import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import uniffi.nova_ffi.TaskRecord

/**
 * A rule NovaAgent runs by itself (`docs/superpowers/specs/2026-12-23-scheduled-rules-design.md`): at [time] ("HH:mm")
 * on [days] (one of [DAYS], or comma-joined day names), or when [contact] messages on [app] ([trigger] "message").
 * [action] is "agent" (answer [request]), "send_text" (send [text]) or "write_reply" (reply from [note]); [mode]
 * "ask_me" posts a notification with a Send button instead of acting. Empty strings mean "not set".
 */
data class ScheduledTask(
    val id: Long = 0,
    val request: String,
    val time: String,
    val days: String,
    val enabled: Boolean = true,
    val trigger: String = "time",
    val contact: String = "",
    val app: String = "",
    val windowFrom: String = "",
    val windowTo: String = "",
    val action: String = "agent",
    val text: String = "",
    val note: String = "",
    val deliver: String = "notify",
    val mode: String = "auto",
    val lastRunMs: Long = 0,
    val lastResult: String = "",
    /** The user's own name for the rule; empty shows [describe] instead. */
    val name: String = "",
) {
    val isTimed: Boolean get() = trigger == "time"

    /** The rule in plain words, as the confirm card and the list show it. */
    val describe: String get() = CoreHolder.describeRule(toRecord())

    /** The policy key of the one outward action this rule may run, or null when it only notifies the user. */
    val actionKey: String? get() = CoreHolder.ruleActionKey(toRecord())

    fun toRecord() = TaskRecord(
        id = id, request = request, time = time, days = days, enabled = enabled, trigger = trigger, contact = contact,
        app = app, windowFrom = windowFrom, windowTo = windowTo, action = action, text = text, note = note,
        deliver = deliver, mode = mode, lastRunMs = lastRunMs, lastResult = lastResult, name = name,
    )

    /** The first run strictly after [now]. */
    fun nextRun(now: LocalDateTime): LocalDateTime {
        val at = LocalTime.parse(time)
        return (0L..7L).map { now.toLocalDate().plusDays(it).atTime(at) }.first { it.isAfter(now) && runsOn(it.dayOfWeek) }
    }

    /** The days of the week on which this task runs. */
    fun selectedDays(): Set<DayOfWeek> = parseDays(days)

    private fun runsOn(day: DayOfWeek) = day in selectedDays()

    /** "Every day at 07:00", or "Monday, Wednesday at 07:00". */
    val whenText: String
        get() {
            val prefix = when (days.trim().lowercase()) {
                "daily" -> "Every day"
                "weekdays" -> "Weekdays"
                "weekends" -> "Weekends"
                else -> {
                    val list = DayOfWeek.entries.filter { it in selectedDays() }
                    when (list.size) {
                        0 -> days
                        1 -> "Every " + list.single().displayName()
                        DayOfWeek.entries.size -> "Every day"
                        else -> list.joinToString(", ") { it.displayName() }
                    }
                }
            }
            val base = "$prefix at $time"
            return if (enabled) base else "$base · Off"
        }

    companion object {
        fun from(r: TaskRecord) = ScheduledTask(
            id = r.id, request = r.request, time = r.time, days = r.days, enabled = r.enabled, trigger = r.trigger,
            contact = r.contact, app = r.app, windowFrom = r.windowFrom, windowTo = r.windowTo, action = r.action,
            text = r.text, note = r.note, deliver = r.deliver, mode = r.mode, lastRunMs = r.lastRunMs,
            lastResult = r.lastResult, name = r.name,
        )

        val DAYS = listOf("daily", "weekdays", "weekends") + DayOfWeek.entries.map { it.name.lowercase() }
        private val WEEKDAYS = setOf(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY,
        )
        private val WEEKENDS = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

        fun parseDays(days: String): Set<DayOfWeek> = when (days.trim().lowercase()) {
            "daily" -> DayOfWeek.entries.toSet()
            "weekdays" -> WEEKDAYS
            "weekends" -> WEEKENDS
            else -> days.split(',')
                .mapNotNull { part ->
                    val name = part.trim()
                    DayOfWeek.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                }
                .toSet()
        }

        fun formatDays(selected: Set<DayOfWeek>): String {
            val ordered = DayOfWeek.entries.filter { it in selected }
            val set = ordered.toSet()
            return when (set) {
                DayOfWeek.entries.toSet() -> "daily"
                WEEKDAYS -> "weekdays"
                WEEKENDS -> "weekends"
                else -> ordered.joinToString(",") { it.name.lowercase() }
            }
        }

        private fun DayOfWeek.displayName(): String =
            name.lowercase().replaceFirstChar { it.uppercase() }
    }
}
