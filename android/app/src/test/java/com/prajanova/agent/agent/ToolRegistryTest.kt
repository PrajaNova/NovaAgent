package com.prajanova.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolRegistryTest {
    private val reg = ToolRegistry()

    @Test fun has35Tools() { assertEquals(35, ToolRegistry().specs.size) }

    @Test fun findFilesNeedsNoQueryAndKnowsScreenshots() {
        val reg = ToolRegistry()
        assertNull(reg.validate(ToolCall("find_files", mapOf("kind" to "screenshot"))))
        assertNull(reg.validate(ToolCall("find_files", emptyMap())))
        assertNull(reg.validate(ToolCall("open_file", mapOf("path" to "/storage/emulated/0/DCIM/a.jpg"))))
    }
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
    @Test fun deleteFilesAndEmailAreConfirm() {
        assertEquals(Risk.CONFIRM, reg.spec("delete_files")!!.risk)
        assertEquals(Risk.CONFIRM, reg.spec("send_email")!!.risk)
        assertEquals(Risk.CONFIRM, reg.spec("reply_notification")!!.risk)
        assertEquals(Risk.CONFIRM, reg.spec("use_app")!!.risk)
        assertEquals(Risk.CONFIRM, reg.spec("screen_confirm")!!.risk)
    }
    @Test fun deleteNoteIsConfirm() { assertEquals(Risk.CONFIRM, reg.spec("delete_note")!!.risk) }
    @Test fun uniqueToolNames() { assertEquals(35, reg.specs.map { it.name }.toSet().size) }

    @Test fun phoneToolSchemas() {
        assertNull(reg.validate(ToolCall("find_files", mapOf("query" to "invoice"))))
        assertNull(reg.validate(ToolCall("find_files", mapOf("query" to "x", "folder" to "Download", "kind" to "PDF"))))
        assertNotNull(reg.validate(ToolCall("find_files", mapOf("query" to "x", "folder" to "Android"))))
        assertNotNull(reg.validate(ToolCall("find_files", mapOf("query" to "x", "kind" to "exe"))))
        assertNull(reg.validate(ToolCall("find_files", emptyMap()))) // no query: list the newest files
        assertNull(reg.validate(ToolCall("read_file", mapOf("path" to "/sdcard/Download/a.txt"))))
        assertNotNull(reg.validate(ToolCall("read_file", mapOf("path" to " "))))
        assertNull(reg.validate(ToolCall("device_info", emptyMap())))
        assertNotNull(reg.validate(ToolCall("device_info", mapOf("x" to "y"))))
        assertNull(reg.validate(ToolCall("toggle", mapOf("setting" to "wifi", "on" to "true"))))
        assertNull(reg.validate(ToolCall("toggle", mapOf("setting" to "MOBILE_DATA", "on" to "False"))))
        assertNotNull(reg.validate(ToolCall("toggle", mapOf("setting" to "airplane", "on" to "true"))))
        assertNotNull(reg.validate(ToolCall("toggle", mapOf("setting" to "wifi", "on" to "yes please"))))
        assertNotNull(reg.validate(ToolCall("toggle", mapOf("setting" to "wifi"))))
    }
    @Test fun onlyToggleIsConfirmAmongPhoneTools() {
        assertEquals(Risk.CONFIRM, reg.spec("toggle")!!.risk)
        for (t in listOf("find_files", "read_file", "device_info")) assertEquals(Risk.SAFE, reg.spec(t)!!.risk)
    }
}
