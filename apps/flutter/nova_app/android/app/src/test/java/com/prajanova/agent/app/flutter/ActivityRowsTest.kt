package com.prajanova.agent.app.flutter

import com.prajanova.agent.core.ChatEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import uniffi.nova_ffi.RunRecord
import uniffi.nova_ffi.TurnSummary

class ActivityRowsTest {
    private fun turn(id: Long, at: Long, source: String, input: String, status: String = "ok", steps: List<String> = emptyList()) =
        TurnSummary(id, source, input, status, at, 10L, steps)

    @Test
    fun turnsAndRuleRunsCarrySourceAndSteps() {
        val turns = listOf(
            turn(1, 1_000_000, "brain", "turn on the torch", steps = listOf("Torch on")),
            turn(2, 2_000_000, "bubble", "book a table", status = "cancelled", steps = listOf("In Booking: book a table")),
            turn(3, 2_950_000, "task", "Goodnight Mom", steps = listOf("Sent “Goodnight Mom”")),
        )
        val chats = listOf(ChatEntity("c1", "turn on the torch", 1_000_500L))
        val rules = listOf(ActivityRows.Rule(7L, "Goodnight text", listOf(RunRecord(1L, 7L, 3_000_000L, "sent", "Goodnight Mom"))))
        val rows = ActivityRows.build(turns, chats, rules, limit = 50, before = null)

        assertEquals(listOf(3_000_000L, 2_000_000L, 1_000_000L), rows.map { it["atMs"] })
        val rule = rows[0]
        assertEquals("rule", rule["kind"])
        assertEquals("rule", rule["source"])
        assertEquals(7L, rule["ruleId"])
        assertEquals(listOf("Sent “Goodnight Mom”"), rule["steps"])
        val bubble = rows[1]
        assertEquals("bubble", bubble["source"])
        assertEquals("Stopped", bubble["result"])
        assertFalse(bubble.containsKey("chatId"))
        val chat = rows[2]
        assertEquals("chat", chat["source"])
        assertEquals("Done", chat["result"])
        assertEquals(listOf("Torch on"), chat["steps"])
        assertEquals("c1", chat["chatId"])
    }

    @Test
    fun ruleRunWithoutATurnFallsBackToItsTextAndPagesByBefore() {
        val rules = listOf(ActivityRows.Rule(1L, "Brief", listOf(RunRecord(1L, 1L, 500L, "notified", "Briefing read"), RunRecord(2L, 1L, 900L, "failed: x", ""))))
        val rows = ActivityRows.build(emptyList(), emptyList(), rules, limit = 1, before = 900L)
        assertEquals(1, rows.size)
        assertEquals(listOf("Briefing read"), rows.single()["steps"])
    }
}
