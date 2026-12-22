package com.prajanova.agent.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolRegistryTest {
    private val reg = ToolRegistry()

    @Test fun has41Tools() { assertEquals(41, ToolRegistry().specs.size) }

    @Test fun uniqueToolNames() { assertEquals(41, reg.specs.map { it.name }.toSet().size) }

    @Test fun delegatesValidateAndNormalizeAcrossFfi() {
        assertNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "600"))))
        assertNotNull(reg.validate(ToolCall("hack", emptyMap())))
        assertEquals("pause", reg.normalize(ToolCall("media", mapOf("action" to "PAUSE"))).args["action"])
    }

    @Test fun blankOptionalParamIsDropped() {
        val n = reg.normalize(ToolCall("whatsapp", mapOf("action" to "send", "contact" to "  ", "text" to "hi")))
        assertFalse(n.args.containsKey("contact"))
        assertNull(reg.validate(n))
    }

    @Test fun blankRequiredParamStillFails() {
        val n = reg.normalize(ToolCall("note", mapOf("text" to "  ")))
        assertEquals("Parameter 'text' is empty", reg.validate(n))
    }
}
