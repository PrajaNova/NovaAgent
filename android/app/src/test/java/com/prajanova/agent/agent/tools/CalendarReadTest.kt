package com.prajanova.agent.agent.tools

import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalendarReadTest {
    private val zone: ZoneId = ZoneId.of("Asia/Kolkata")
    private val now = LocalDateTime.of(2026, 12, 16, 14, 30) // Wednesday

    private fun ms(y: Int, mo: Int, d: Int, h: Int = 0, mi: Int = 0) =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    @Test fun todayWindowIsMidnightToMidnight() {
        val (from, to) = calendarWindow(CalRange.TODAY, now, zone)
        assertEquals(ms(2026, 12, 16), from)
        assertEquals(ms(2026, 12, 17), to)
    }

    @Test fun tomorrowWindowIsTheNextDay() {
        val (from, to) = calendarWindow(CalRange.TOMORROW, now, zone)
        assertEquals(ms(2026, 12, 17), from)
        assertEquals(ms(2026, 12, 18), to)
    }

    @Test fun weekWindowIsTodayPlusSevenDays() {
        val (from, to) = calendarWindow(CalRange.WEEK, now, zone)
        assertEquals(ms(2026, 12, 16), from)
        assertEquals(ms(2026, 12, 23), to)
    }

    @Test fun rangeParsingDefaultsToToday() {
        assertEquals(CalRange.TODAY, calRange(null))
        assertEquals(CalRange.TODAY, calRange("today"))
        assertEquals(CalRange.TOMORROW, calRange("tomorrow"))
        assertEquals(CalRange.WEEK, calRange("week"))
        assertEquals(CalRange.TODAY, calRange("gibberish"))
    }

    @Test fun formatsTimedAndAllDayEventsWrappedUntrusted() {
        val events = listOf(
            CalEvent("Standup", ms(2026, 12, 16, 9, 0), ms(2026, 12, 16, 9, 30), allDay = false, location = "Room 2"),
            CalEvent("Holiday", ms(2026, 12, 16), ms(2026, 12, 17), allDay = true, location = null),
        )
        val out = formatCalendar(events, zone)
        assertTrue(out, out.startsWith("<untrusted source=\"calendar\">"))
        assertTrue(out, out.trimEnd().endsWith("</untrusted>"))
        assertTrue(out, "09:00" in out && "09:30" in out)
        assertTrue(out, "Standup" in out)
        assertTrue(out, "Room 2" in out)
        assertTrue(out, "All day" in out && "Holiday" in out)
    }

    @Test fun capsTheNumberOfEvents() {
        val many = (0 until 50).map { CalEvent("E$it", ms(2026, 12, 16, 8, 0), ms(2026, 12, 16, 9, 0), false, null) }
        val out = formatCalendar(many, zone)
        assertTrue(out, "E0" in out)
        assertFalse(out, "E${MAX_CALENDAR_EVENTS}" in out)
        assertTrue(out, "more" in out) // a "+N more" line
    }
}
