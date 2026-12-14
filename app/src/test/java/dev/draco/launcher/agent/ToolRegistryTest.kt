package dev.draco.launcher.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolRegistryTest {
    private val reg = ToolRegistry()

    @Test fun has15Tools() { assertEquals(15, ToolRegistry().specs.size) }
    @Test fun validTimer() { assertNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "600")))) }
    @Test fun rejectsUnknownTool() { assertNotNull(reg.validate(ToolCall("hack", emptyMap()))) }
    @Test fun rejectsMissingRequired() { assertNotNull(reg.validate(ToolCall("message", mapOf("who" to "mom")))) }
    @Test fun rejectsBadTime() { assertNotNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "25:00")))) }
    @Test fun rejectsUnknownParam() { assertNotNull(reg.validate(ToolCall("note", mapOf("text" to "x", "evil" to "y")))) }
    @Test fun enumCaseInsensitive() { assertEquals("pause", reg.normalize(ToolCall("media", mapOf("action" to "PAUSE"))).args["action"]) }
    @Test fun messageIsConfirm() { assertEquals(Risk.CONFIRM, reg.spec("message")!!.risk) }

    @Test fun validTimeAndBounds() {
        assertNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "00:00"))))
        assertNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "23:59", "label" to "x"))))
        assertNotNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "7:5"))))
        assertNotNull(reg.validate(ToolCall("set_alarm", mapOf("time" to "12:60"))))
    }
    @Test fun intMustBeNonNegativeInteger() {
        assertNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "0"))))
        assertNotNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "-5"))))
        assertNotNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "1.5"))))
        assertNotNull(reg.validate(ToolCall("delete_note", mapOf("id" to "abc"))))
    }
    @Test fun datetimeAcceptsMinutesAndSeconds() {
        assertNull(reg.validate(ToolCall("remind", mapOf("text" to "x", "at" to "2026-12-14T09:30"))))
        assertNull(reg.validate(ToolCall("remind", mapOf("text" to "x", "at" to "2026-12-14T09:30:15"))))
        assertNotNull(reg.validate(ToolCall("remind", mapOf("text" to "x", "at" to "tomorrow"))))
        assertNotNull(reg.validate(ToolCall("remind", mapOf("text" to "x", "at" to "2026-13-40T09:30"))))
    }
    @Test fun enumRejectsOutsideList() {
        assertNotNull(reg.validate(ToolCall("media", mapOf("action" to "explode"))))
        assertNull(reg.validate(ToolCall("media", mapOf("action" to "NEXT"))))
    }
    @Test fun optionalParamsMayBeOmitted() {
        assertNull(reg.validate(ToolCall("navigate", mapOf("destination" to "home"))))
        assertNull(reg.validate(ToolCall("list_notes", emptyMap())))
    }
    @Test fun deleteNoteIsConfirm() { assertEquals(Risk.CONFIRM, reg.spec("delete_note")!!.risk) }
    @Test fun uniqueToolNames() { assertEquals(15, reg.specs.map { it.name }.toSet().size) }
}
