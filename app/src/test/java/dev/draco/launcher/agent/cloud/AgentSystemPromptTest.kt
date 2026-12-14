package dev.draco.launcher.agent.cloud

import java.time.LocalDateTime
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentSystemPromptTest {
    @Test fun includesDateTimeWeekdayAndRules() {
        val default = Locale.getDefault()
        Locale.setDefault(Locale.GERMANY)
        try {
            val t = AgentSystemPrompt.text(LocalDateTime.of(2026, 12, 14, 9, 5))
            assertTrue(t, t.contains("Monday"))
            assertTrue(t, t.contains("2026-12-14"))
            assertTrue(t, t.contains("09:05"))
            assertTrue(t, t.contains("launcher"))
            assertTrue(t, t.contains("phone numbers"))
            assertTrue(t, t.contains("3 sentences"))
        } finally {
            Locale.setDefault(default)
        }
    }
}
