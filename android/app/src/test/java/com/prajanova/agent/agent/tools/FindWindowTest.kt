package com.prajanova.agent.agent.tools

import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FindWindowTest {
    private val zone = ZoneId.of("Asia/Singapore")
    private val now = LocalDateTime.of(2026, 12, 16, 10, 30)

    private fun ms(y: Int, m: Int, d: Int, h: Int = 0, min: Int = 0) =
        LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()

    @Test fun todayIsMidnightToMidnight() {
        assertEquals(FindWindow(ms(2026, 12, 16), ms(2026, 12, 17)), FindWindow.resolve("today", null, now, zone))
    }

    @Test fun yesterdayIsTheDayBefore() {
        assertEquals(FindWindow(ms(2026, 12, 15), ms(2026, 12, 16)), FindWindow.resolve("yesterday", null, now, zone))
    }

    @Test fun lastSevenAndThirtyDaysRunFromThatManyDaysAgoToNow() {
        assertEquals(FindWindow(ms(2026, 12, 9, 10, 30), null), FindWindow.resolve("last_7_days", null, now, zone))
        assertEquals(FindWindow(ms(2026, 11, 16, 10, 30), null), FindWindow.resolve("last_30_days", null, now, zone))
    }

    @Test fun anExactDateWinsOverThePeriod() {
        assertEquals(FindWindow(ms(2025, 12, 10), ms(2025, 12, 11)), FindWindow.resolve("today", "2025-12-10", now, zone))
    }

    @Test fun noFilterMeansNoWindow() {
        assertEquals(FindWindow(null, null), FindWindow.resolve(null, null, now, zone))
    }

    @Test fun anUnreadableDateIsRejectedSoTheModelCanFixIt() {
        assertNull(FindWindow.resolve(null, "yesterday-ish", now, zone))
        assertNull(FindWindow.resolve(null, "2026-13-40", now, zone))
        assertNull(FindWindow.resolve("someday", null, now, zone))
    }
}
