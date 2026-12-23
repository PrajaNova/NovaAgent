package com.prajanova.agent.platform.widget

import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.host.phone.CalEvent
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import uniffi.nova_ffi.ReminderRecord

enum class TodayKind { EVENT, TASK, REMINDER }

/** One row of the Today widget. */
data class TodayItem(
    val kind: TodayKind,
    /** event: "<eventId>-<startMillis>", task: "<taskId>", reminder: its key. */
    val id: String,
    val title: String,
    /** "HH:mm", or "All day". */
    val timeText: String,
    /** Epoch millis; all-day events use the start of today, so they sort first. */
    val sortKey: Long,
    /** The time is before now (never for all-day events). */
    val past: Boolean,
    val ticked: Boolean,
    /** The day this row belongs to, as yyyy-MM-dd. */
    val date: String,
) {
    /** Key of this row's tick, such as "task:12:2026-12-24". */
    val tickKey: String get() = tickKey(kind, id, date)
}

fun tickKey(kind: TodayKind, id: String, date: String): String = "${kind.name.lowercase()}:$id:$date"

private val HOUR_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/**
 * Today's rows, soonest first: [events] as given (the caller reads today's window), [tasks] that are enabled and run
 * on today's weekday, and [reminders] due today. [ticks] holds the tick keys that are set.
 */
fun todayItems(
    events: List<CalEvent>,
    tasks: List<ScheduledTask>,
    reminders: List<ReminderRecord>,
    ticks: Set<String>,
    now: LocalDateTime,
    zone: ZoneId,
): List<TodayItem> {
    val today: LocalDate = now.toLocalDate()
    val date = today.toString()
    val startOfDay = today.atStartOfDay(zone).toInstant().toEpochMilli()
    val nowMillis = now.atZone(zone).toInstant().toEpochMilli()

    fun item(kind: TodayKind, id: String, title: String, at: Long, allDay: Boolean): TodayItem {
        val timeText = if (allDay) "All day" else Instant.ofEpochMilli(at).atZone(zone).format(HOUR_MINUTE)
        return TodayItem(
            kind = kind,
            id = id,
            title = title,
            timeText = timeText,
            sortKey = if (allDay) startOfDay else at,
            past = !allDay && at < nowMillis,
            ticked = tickKey(kind, id, date) in ticks,
            date = date,
        )
    }

    val rows = buildList {
        events.forEach { e ->
            // A timed event that started before today (still running) shows at the start of the day.
            add(item(TodayKind.EVENT, "${e.id}-${e.start}", e.title, maxOf(e.start, startOfDay), e.allDay))
        }
        tasks.filter { it.enabled && today.dayOfWeek in it.selectedDays() }.forEach { t ->
            val at = runCatching { LocalTime.parse(t.time) }.getOrNull() ?: return@forEach
            add(item(TodayKind.TASK, t.id.toString(), t.request, today.atTime(at).atZone(zone).toInstant().toEpochMilli(), false))
        }
        reminders.filter { Instant.ofEpochMilli(it.atMillis).atZone(zone).toLocalDate() == today }.forEach { r ->
            add(item(TodayKind.REMINDER, r.key, r.text, r.atMillis, false))
        }
    }
    return rows.sortedWith(compareBy<TodayItem> { it.sortKey }.thenBy { it.title })
}
