package com.prajanova.agent.platform.schedule

import com.prajanova.agent.core.ScheduledTask
import org.junit.Assert.assertEquals
import org.junit.Test

class RuleMatcherTest {
    private var now = 0L
    private val fired = mutableListOf<Pair<Long, Int>>()
    private val mom = ScheduledTask(
        id = 1, request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp",
        action = "write_reply", note = "asleep", windowFrom = "22:00", windowTo = "08:00",
    )
    private var rules = listOf(mom)

    private fun matcher() = RuleMatcher(
        rules = { rules },
        nowMs = { now },
        enqueue = { id, notice -> fired += id to notice },
        inWindow = { from, to, hhmm -> from.isEmpty() || (hhmm >= from || hhmm < to) },
    )

    @Test fun matchesTitleIgnoringCaseAndSymbols() {
        val m = matcher()
        m.onPosted("com.whatsapp", "MOM ❤️", isGroup = false, noticeId = 5, hhmm = "23:00")
        assertEquals(listOf(1L to 5), fired)
        now += 1_000_000
        m.onPosted("com.whatsapp", "Mom (2 messages)", isGroup = false, noticeId = 6, hhmm = "23:30")
        assertEquals(1L to 6, fired.last())
    }

    @Test fun ignoresOtherApps() {
        matcher().onPosted("org.telegram.messenger", "Mom", false, 5, "23:00")
        assertEquals(emptyList<Pair<Long, Int>>(), fired)
    }

    @Test fun ignoresGroupChats() {
        val m = matcher()
        m.onPosted("com.whatsapp", "Mom", isGroup = true, noticeId = 5, hhmm = "23:00")
        m.onPosted("com.whatsapp", "Family: Mom", isGroup = false, noticeId = 6, hhmm = "23:00")
        assertEquals(emptyList<Pair<Long, Int>>(), fired)
    }

    @Test fun outsideWindowDoesNotFire() {
        matcher().onPosted("com.whatsapp", "Mom", false, 5, "12:00")
        assertEquals(emptyList<Pair<Long, Int>>(), fired)
    }

    @Test fun firesOncePer15Minutes() {
        val m = matcher()
        m.onPosted("com.whatsapp", "Mom", false, 5, "23:00")
        now += 899_999
        m.onPosted("com.whatsapp", "Mom", false, 5, "23:14")
        assertEquals(1, fired.size)
        now += 1
        m.onPosted("com.whatsapp", "Mom", false, 5, "23:15")
        assertEquals(2, fired.size)
    }

    @Test fun ignoresRepostAfterOwnReply() {
        val m = matcher()
        rules = listOf(mom.copy(windowFrom = "", windowTo = ""))
        m.markOwnReply(5)
        m.onPosted("com.whatsapp", "Mom", false, 5, "12:00")
        assertEquals(emptyList<Pair<Long, Int>>(), fired)
        now += 60_001
        m.onPosted("com.whatsapp", "Mom", false, 5, "12:01")
        assertEquals(1, fired.size)
    }

    @Test fun disabledRuleNeverFires() {
        rules = listOf(mom.copy(enabled = false))
        matcher().onPosted("com.whatsapp", "Mom", false, 5, "23:00")
        assertEquals(emptyList<Pair<Long, Int>>(), fired)
    }
}
