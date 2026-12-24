package com.prajanova.agent.app.flutter

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nova_ffi.AllowListStore
import uniffi.nova_ffi.Decision

class RustAlwaysAllowTest {
    @Test
    fun savesOnlyWhatPolicyAllowsAndSavedTapsSkipOnlyWhenClean() {
        val store = RustAlwaysAllow(AllowListStore.openInMemory(), clock = { 1L })
        val mom = ToolCall("message", mapOf("who" to "Mom", "text" to "hi"))
        assertEquals("Message to Mom", store.labelFor(mom))
        assertNull(store.labelFor(ToolCall("delete_note", mapOf("id" to "1"))))
        assertFalse(store.add(ToolCall("delete_note", mapOf("id" to "1"))))

        val tap = ToolCall("screen_confirm", mapOf("what" to "In WhatsApp: tap \"Send\"", "app" to "WhatsApp", "button" to "Send"))
        assertTrue(store.add(tap))
        assertEquals(listOf("Tap Send in WhatsApp"), store.list().map { it.label })
        val keys = store.keys()
        val again = ToolCall("screen_confirm", mapOf("app" to "WhatsApp", "button" to "Send"))
        assertEquals(Decision.RUN, CoreHolder.decideCall(again, keys, tainted = false, targetApp = "WhatsApp"))
        assertEquals(Decision.ASK_FIRST, CoreHolder.decideCall(again, keys, tainted = true, targetApp = "WhatsApp"))

        store.remove(store.list().single().key)
        assertTrue(store.list().isEmpty())
    }
}
