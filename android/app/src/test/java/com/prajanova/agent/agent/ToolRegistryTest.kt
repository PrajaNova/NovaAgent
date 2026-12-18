package com.prajanova.agent.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ToolRegistryTest {
    private val reg = ToolRegistry()

    @Test fun has35Tools() { assertEquals(35, ToolRegistry().specs.size) }

    @Test fun uniqueToolNames() { assertEquals(35, reg.specs.map { it.name }.toSet().size) }

    @Test fun delegatesValidateAndNormalizeAcrossFfi() {
        assertNull(reg.validate(ToolCall("set_timer", mapOf("seconds" to "600"))))
        assertNotNull(reg.validate(ToolCall("hack", emptyMap())))
        assertEquals("pause", reg.normalize(ToolCall("media", mapOf("action" to "PAUSE"))).args["action"])
    }
}
