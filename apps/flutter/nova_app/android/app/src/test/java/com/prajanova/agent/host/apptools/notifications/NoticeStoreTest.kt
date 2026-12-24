package com.prajanova.agent.host.apptools.notifications

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoticeStoreTest {
    private fun NoticeStore.msg(key: String, app: String, who: String, text: String, reply: ((String) -> Boolean)? = null) =
        add(key, "pkg.$app", app, who, text, 1_000L, reply = reply)

    @Test fun newestFirstAndFilteredByApp() {
        val s = NoticeStore()
        s.msg("a", "WhatsApp", "Mom", "call me")
        s.msg("b", "Gmail", "Boss", "report")
        s.msg("c", "WhatsApp", "Sam", "lunch?")
        assertEquals(listOf("Sam", "Boss", "Mom"), s.recent(null, 10).map { it.title })
        assertEquals(listOf("Sam", "Mom"), s.recent("whatsapp", 10).map { it.title })
        assertEquals(1, s.recent(null, 1).size)
    }

    @Test fun anUpdatedNotificationKeepsItsIdAndShowsTheNewText() {
        val s = NoticeStore()
        s.msg("a", "WhatsApp", "Mom", "call me")
        val id = s.recent(null, 1).single().id
        s.msg("a", "WhatsApp", "Mom", "now please")
        val after = s.recent(null, 10).single()
        assertEquals(id, after.id)
        assertEquals("now please", after.text)
    }

    @Test fun removedAndOverflowedNotificationsAreForgotten() {
        val s = NoticeStore(max = 2)
        s.msg("a", "X", "1", "t")
        s.msg("b", "X", "2", "t")
        s.msg("c", "X", "3", "t")
        assertEquals(listOf("3", "2"), s.recent(null, 10).map { it.title })
        s.remove("c")
        assertEquals(listOf("2"), s.recent(null, 10).map { it.title })
        s.clear()
        assertTrue(s.recent(null, 10).isEmpty())
    }

    @Test fun replySendsThroughTheNotificationsOwnAction() {
        val sent = mutableListOf<String>()
        val s = NoticeStore()
        s.msg("a", "WhatsApp", "Mom", "call me") { sent += it; true }
        s.msg("b", "Gmail", "Boss", "report")
        val mom = s.recent("WhatsApp", 1).single()
        val boss = s.recent("Gmail", 1).single()
        assertTrue(mom.canReply)
        assertFalse(boss.canReply)
        assertTrue(s.reply(mom.id, "running late"))
        assertEquals(listOf("running late"), sent)
        assertFalse(s.reply(boss.id, "x"))
        assertFalse(s.reply(999, "x"))
        assertNull(s.find(999))
    }

    @Test fun longTextIsCut() {
        val s = NoticeStore()
        s.msg("a", "X", "t".repeat(500), "x".repeat(2000))
        val n = s.recent(null, 1).single()
        assertEquals(NoticeStore.MAX_TITLE, n.title.length)
        assertEquals(NoticeStore.MAX_TEXT, n.text.length)
    }

    @Test fun historyIsCappedToLastTen() {
        val s = NoticeStore()
        val lines = (1..12).map { "Mom: msg $it" }
        s.add("a", "pkg.wa", "WhatsApp", "Mom", "msg 12", 1_000L, history = lines, reply = null)
        assertEquals((3..12).map { "Mom: msg $it" }, s.recent(null, 1).single().history)
    }
}
