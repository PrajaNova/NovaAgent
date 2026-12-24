package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.HomeUiState
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CardGuardTest {
    private fun confirm(id: Long, shownAt: Long) = AgentCard.Confirm(listOf("Send"), emptyList(), id = id, shownAtMs = shownAt)

    @Test
    fun tapCountsOnlyOnTheShownCardAfterTheArm() {
        val s = HomeUiState(thread = listOf(ThreadItem.AgentItem(3L, confirm(8L, shownAt = 1_000L))), actionableTurnId = 3L)
        val id = "confirm:3:8"
        assertEquals(CardGuard.Refusal.NOT_ARMED, CardGuard.check(s, 3L, id, CardGuard.Kind.CONFIRM, 1_000L + PERMISSION_ARM_MS - 1))
        assertNull(CardGuard.check(s, 3L, id, CardGuard.Kind.CONFIRM, 1_000L + PERMISSION_ARM_MS))
        assertEquals(CardGuard.Refusal.STALE_CARD, CardGuard.check(s, 3L, "confirm:3:7", CardGuard.Kind.CONFIRM, 9_999L))
        assertEquals(CardGuard.Refusal.WRONG_KIND, CardGuard.check(s, 3L, null, CardGuard.Kind.CONTACT, 9_999L))
        assertEquals(CardGuard.Refusal.NOT_ACTIONABLE, CardGuard.check(s.copy(actionableTurnId = null), 3L, id, CardGuard.Kind.CONFIRM, 9_999L))
        assertEquals(CardGuard.Refusal.NOT_ACTIONABLE, CardGuard.check(s, 4L, id, CardGuard.Kind.CONFIRM, 9_999L))
    }

    @Test
    fun streamToolCardUsesStreamShownAtAndPrefixedId() {
        val stream = AgentCard.Stream("q", toolCard = confirm(2L, shownAt = 0L), toolCardShownAtMs = 5_000L)
        val s = HomeUiState(thread = listOf(ThreadItem.AgentItem(6L, stream)), actionableTurnId = 6L)
        assertEquals(CardGuard.Refusal.NOT_ARMED, CardGuard.check(s, 6L, "stream-confirm:6:2", CardGuard.Kind.CONFIRM, 5_100L))
        assertNull(CardGuard.check(s, 6L, "stream-confirm:6:2", CardGuard.Kind.CONFIRM, 5_000L + PERMISSION_ARM_MS))
        // The id Dart was sent is the one checked.
        assertEquals("stream-confirm:6:2", (HostCodec.card(6L, stream)["toolCard"] as Map<*, *>)["id"])
        // A finished stream takes no taps.
        val done = s.copy(thread = listOf(ThreadItem.AgentItem(6L, stream.copy(running = false))))
        assertEquals(CardGuard.Refusal.NOT_ACTIONABLE, CardGuard.check(done, 6L, "stream-confirm:6:2", CardGuard.Kind.CONFIRM, 99_000L))
    }

    @Test
    fun permissionAndContactCardsAreGuardedToo() {
        val perm = AgentCard.NeedsPermission("p", "m", "in", requestSeq = 4L, shownAtMs = 100L)
        val s = HomeUiState(thread = listOf(ThreadItem.AgentItem(1L, perm)), actionableTurnId = 1L)
        assertEquals(CardGuard.Refusal.NOT_ARMED, CardGuard.check(s, 1L, "perm-req:1:4", CardGuard.Kind.PERMISSION, 200L))
        assertNull(CardGuard.check(s, 1L, "perm-req:1:4", CardGuard.Kind.PERMISSION, 100L + PERMISSION_ARM_MS))
    }
}
