package com.prajanova.agent.host.apptools.notifications

import com.prajanova.agent.core.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DigestTest {
    @Test
    fun onlyTheGeneralCatchUpGetsADigest() {
        assertTrue(Digest.isCatchUp(ToolCall("notifications", mapOf("action" to "summary"))))
        assertTrue(Digest.isCatchUp(ToolCall("notifications", mapOf("action" to "read", "limit" to "5"))))
        assertFalse(Digest.isCatchUp(ToolCall("notifications", mapOf("action" to "summary", "who" to "Mom"))))
        assertFalse(Digest.isCatchUp(ToolCall("notifications", mapOf("action" to "reply", "text" to "ok"))))
        assertFalse(Digest.isCatchUp(ToolCall("whatsapp", mapOf("action" to "read"))))
    }

    @Test
    fun repliableMessagesComeFirstThenAppsGrouped() {
        val items = listOf(
            NoticeView(1, "WhatsApp", "Sam", "Still on for 6?", 0L, canReply = true),
            NoticeView(2, "Bank", "Payment", "₹500 paid", 0L, canReply = false),
            NoticeView(3, "Messages", "Mom", "Call me", 0L, canReply = true),
            NoticeView(4, "Bank", "", "Statement ready", 0L, canReply = false),
        )
        assertEquals(
            listOf(
                DigestSection("messages", "Messages", listOf(DigestItem("Sam", "Still on for 6?", "Sam"), DigestItem("Mom", "Call me", "Mom"))),
                DigestSection("notifications", "Bank", listOf(DigestItem("Payment", "₹500 paid"), DigestItem("Bank", "Statement ready"))),
            ),
            Digest.build(items),
        )
        assertEquals(emptyList<DigestSection>(), Digest.build(emptyList()))
    }
}
