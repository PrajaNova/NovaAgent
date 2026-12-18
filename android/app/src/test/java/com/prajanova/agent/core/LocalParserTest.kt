package com.prajanova.agent.core

import com.prajanova.agent.platform.apps.appEntryOf
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalParserTest {
    private val now = LocalDateTime.parse("2026-12-14T09:00")
    private val apps = listOf(
        appEntryOf("Spotify", "com.spotify", "Main", 0, false),
        appEntryOf("Maps", "com.maps", "Main", 0, false),
        appEntryOf("Phone", "com.phone", "Main", 0, false),
        appEntryOf("Gmail", "com.gmail", "Main", 10, true),
        appEntryOf("Gmail", "com.gmail", "Main", 0, false),
    )
    private val registry = ToolRegistry()
    private val parser = LocalParser({ apps }, registry)

    private fun c(tool: String, vararg a: Pair<String, String>) = listOf(ToolCall(tool, mapOf(*a)))
    private fun p(input: String) = parser.parse(input, now)

    @Test fun asciiDigitsUnderArabicLocale() {
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar"))
            assertEquals(c("set_alarm", "time" to "07:00"), p("alarm 7am"))
            assertEquals(c("set_timer", "seconds" to "600"), p("timer 10 min"))
        } finally {
            java.util.Locale.setDefault(old)
        }
    }

    @Test fun allOutputsValidate() {
        for (i in listOf("open spotify", "call mom", "alarm 7am", "timer 1 hr")) {
            p(i)!!.forEach { assertNull(registry.validate(it)) }
        }
    }
}
