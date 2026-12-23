package com.prajanova.agent.host.phone

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** One calendar event. [start]/[end] are epoch millis; [title]/[location] come from other people, so untrusted. */
data class CalEvent(
    val title: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean,
    val location: String?,
    /** The calendar event's id (Instances.EVENT_ID); 0 when unknown. */
    val id: Long = 0,
)

enum class CalRange { TODAY, TOMORROW, WEEK }

/** Reads calendar events in a time window. The real impl needs READ_CALENDAR; tests fake it. */
interface CalendarReader {
    fun hasPermission(): Boolean

    /** Events overlapping [fromMillis, toMillis), soonest first. Empty when none or not permitted. */
    fun events(fromMillis: Long, toMillis: Long): List<CalEvent>

    companion object {
        fun create(context: Context): CalendarReader = AndroidCalendarReader(context.applicationContext)
    }
}

const val MAX_CALENDAR_EVENTS = 20

/** Maps a [range] word to the enum; unknown or null means [CalRange.TODAY]. */
fun calRange(word: String?): CalRange = when (word?.trim()?.lowercase(Locale.US)) {
    "tomorrow" -> CalRange.TOMORROW
    "week", "this_week", "this week" -> CalRange.WEEK
    else -> CalRange.TODAY
}

/** The [fromMillis, toMillis) window for [range], anchored on [now] in [zone]. */
fun calendarWindow(range: CalRange, now: LocalDateTime, zone: ZoneId): Pair<Long, Long> {
    val startOfToday = now.toLocalDate().atStartOfDay(zone)
    val (from, to) = when (range) {
        CalRange.TODAY -> startOfToday to startOfToday.plusDays(1)
        CalRange.TOMORROW -> startOfToday.plusDays(1) to startOfToday.plusDays(2)
        CalRange.WEEK -> startOfToday to startOfToday.plusDays(7)
    }
    return from.toInstant().toEpochMilli() to to.toInstant().toEpochMilli()
}

/** The events as untrusted text for the model: one line each, capped, with a "+N more" line when trimmed. */
fun formatCalendar(events: List<CalEvent>, zone: ZoneId): String {
    val shown = events.take(MAX_CALENDAR_EVENTS)
    return buildString {
        append("<untrusted source=\"calendar\">\n")
        shown.forEach { e -> append(calendarLine(e, zone)).append('\n') }
        val extra = events.size - shown.size
        if (extra > 0) append("+$extra more\n")
        append("</untrusted>")
    }
}

private fun calendarLine(e: CalEvent, zone: ZoneId): String {
    val loc = e.location?.takeIf { it.isNotBlank() }?.let { "  ($it)" } ?: ""
    if (e.allDay) return "All day  ${e.title}$loc"
    val start = Instant.ofEpochMilli(e.start).atZone(zone)
    val end = Instant.ofEpochMilli(e.end).atZone(zone)
    return "${DAY.format(start)} ${HM.format(start)}–${HM.format(end)}  ${e.title}$loc"
}

private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.ENGLISH)
private val HM = DateTimeFormatter.ofPattern("HH:mm", Locale.ENGLISH)

/** Queries [CalendarContract.Instances] for events in the window; empty list on no permission or error. */
private class AndroidCalendarReader(private val ctx: Context) : CalendarReader {
    override fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED

    override fun events(fromMillis: Long, toMillis: Long): List<CalEvent> {
        if (!hasPermission()) return emptyList()
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().let {
            ContentUris.appendId(it, fromMillis)
            ContentUris.appendId(it, toMillis)
            it.build()
        }
        val cols = arrayOf(
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.EVENT_ID,
        )
        return try {
            ctx.contentResolver.query(uri, cols, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { c ->
                buildList {
                    while (c.moveToNext()) {
                        add(
                            CalEvent(
                                title = c.getString(0)?.takeIf { it.isNotBlank() } ?: "(no title)",
                                start = c.getLong(1),
                                end = c.getLong(2),
                                allDay = c.getInt(3) != 0,
                                location = c.getString(4),
                                id = c.getLong(5),
                            ),
                        )
                    }
                }
            }.orEmpty()
        } catch (_: Exception) {
            emptyList()
        }
    }
}
