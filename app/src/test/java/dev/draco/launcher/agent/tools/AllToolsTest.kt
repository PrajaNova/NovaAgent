package dev.draco.launcher.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AllToolsTest {
    @Test
    fun everyToolHasAUniqueName() {
        assertEquals(ALL_TOOLS.size, ALL_TOOLS.map { it.spec.name }.toSet().size)
    }

    @Test
    fun callAndMessageAreContactTools() {
        assertTrue(Call is ContactTool)
        assertTrue(Message is ContactTool)
        assertEquals(setOf("phone_call", "message"), ALL_TOOLS.filterIsInstance<ContactTool>().map { it.spec.name }.toSet())
    }

    @Test
    fun theFourAlwaysOfferedToolsAreCore() {
        assertEquals(setOf("open_app", "set_alarm", "set_timer", "web_search"), ALL_TOOLS.filter { it.core }.map { it.spec.name }.toSet())
    }
}
