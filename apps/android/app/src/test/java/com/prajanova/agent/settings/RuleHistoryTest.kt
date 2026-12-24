package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nova_ffi.RunRecord

class RuleHistoryTest {
    private val hour = 60 * 60 * 1000L
    private val askMe = ScheduledTask(id = 1, request = "", time = "22:00", days = "daily", contact = "Mom", action = "send_text", text = "Goodnight", mode = "ask_me")
    private fun run(id: Long, at: Long, result: String, text: String = "Goodnight") = RunRecord(id, 1, at, result, text)

    @Test
    fun aSentAskMeRunReplacesItsWaitingRow() {
        val rows = historyEntries(listOf(run(1, 100, "waiting for your tap"), run(2, 100, "sent", "Sent to Mom: “Goodnight”")), askMe, nowMs = 200)
        assertEquals(1, rows.size)
        assertEquals(RunStatus.Done, rows[0].status)
        assertEquals("Sent to Mom: “Goodnight”", rows[0].text)
    }

    @Test
    fun aNotifiedRunReadsCompletedAndAFailureStartsWithACapital() {
        val brief = ScheduledTask(id = 1, request = "news", time = "08:00", days = "daily")
        val rows = historyEntries(listOf(run(1, 0, "notified", "Top news"), run(2, hour, "failed: the phone brain isn't downloaded", "the phone brain isn't downloaded")), brief, nowMs = 2 * hour)
        assertEquals("Completed", rows[0].label)
        assertEquals("Failed", rows[1].label)
        assertEquals("The phone brain isn't downloaded", rows[1].text)
    }

    @Test
    fun theLatestWaitingRunCanBeSentWithin12Hours() {
        val rows = historyEntries(listOf(run(1, 0, "waiting for your tap")), askMe, nowMs = 11 * hour)
        assertTrue(rows.single().canSend)
        assertFalse(historyEntries(listOf(run(1, 0, "waiting for your tap")), askMe, nowMs = 13 * hour).single().canSend)
    }

    @Test
    fun anOlderWaitingRunOrAMessageRuleCannotBeSentFromHere() {
        val rows = historyEntries(listOf(run(1, 0, "waiting for your tap"), run(2, hour, "failed: locked")), askMe, nowMs = 2 * hour)
        assertFalse(rows[0].canSend)
        val reply = askMe.copy(trigger = "message", time = "", action = "write_reply", note = "asleep")
        assertFalse(historyEntries(listOf(run(1, 0, "waiting for your tap")), reply, nowMs = hour).single().canSend)
    }
}
