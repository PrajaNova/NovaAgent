package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.HomeUiState
import com.prajanova.agent.chat.ThreadItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDiffTest {
    @Test
    fun firstEventIsFullThenOrderAndChangedItemsOnly() {
        val diff = ChatDiff { emptyList() }
        val a = HomeUiState(thread = listOf(ThreadItem.UserMsg(1L, "hi"), ThreadItem.AgentItem(1L, AgentCard.Working("Thinking…"))))
        val first = diff.next(a)
        assertEquals(2, (first["items"] as List<*>).size)
        assertFalse(first.containsKey("order"))

        val b = a.copy(thread = listOf(a.thread[0], ThreadItem.AgentItem(1L, AgentCard.Status("Stopped"))), query = "x")
        val second = diff.next(b)
        assertFalse(second.containsKey("items"))
        assertEquals(listOf("user:1", "agent:1"), second["order"])
        val upserts = second["upserts"] as List<*>
        assertEquals(1, upserts.size)
        assertEquals("agent:1", (upserts[0] as Map<*, *>)["key"])
        assertEquals("x", second["query"])

        val third = diff.next(b.copy(thread = emptyList()))
        assertEquals(emptyList<String>(), third["order"])
        assertTrue((third["upserts"] as List<*>).isEmpty())
    }

    @Test
    fun stepsFollowStatusLines() {
        val tracker = StepTracker()
        val s1 = HomeUiState(thread = listOf(ThreadItem.AgentItem(2L, AgentCard.Stream("q", status = "Searching the web"))))
        tracker.observe(s1)
        val s2 = HomeUiState(thread = listOf(ThreadItem.AgentItem(2L, AgentCard.Stream("q", status = "Reading a page", queuedTools = 2))))
        tracker.observe(s2)
        assertEquals(
            listOf(StepUi("Searching the web", "done"), StepUi("Reading a page", "running"), StepUi("2 more actions", "todo")),
            tracker.steps(2L),
        )
        tracker.observe(HomeUiState(thread = listOf(ThreadItem.AgentItem(2L, AgentCard.Stream("q", status = null, running = false)))))
        assertEquals(listOf(StepUi("Searching the web", "done"), StepUi("Reading a page", "done")), tracker.steps(2L))
    }
}
