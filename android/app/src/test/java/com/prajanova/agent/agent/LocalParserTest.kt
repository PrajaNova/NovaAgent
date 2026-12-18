package com.prajanova.agent.agent

import com.prajanova.agent.apps.appEntryOf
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

    @Test fun table() {
        val cases: List<Pair<String, List<ToolCall>?>> = listOf(
            "open spotify" to c("open_app", "name" to "Spotify"),
            "Spotify" to c("open_app", "name" to "Spotify"),
            "launch spot" to c("open_app", "name" to "Spotify"),
            "open gmail" to c("open_app", "name" to "Gmail"),
            "call mom" to c("phone_call", "who" to "mom"),
            "text riya i'm late and sorry" to c("message", "who" to "riya", "text" to "i'm late and sorry"),
            "message +919876543210 hi" to c("message", "who" to "+919876543210", "text" to "hi"),
            "timer 10 min" to c("set_timer", "seconds" to "600"),
            "set a timer for 10 minutes" to c("set_timer", "seconds" to "600"),
            "timer 90 sec" to c("set_timer", "seconds" to "90"),
            "timer 1 hr 30 min" to c("set_timer", "seconds" to "5400"),
            "alarm 7am" to c("set_alarm", "time" to "07:00"),
            "wake me at 7" to c("set_alarm", "time" to "07:00"),
            "alarm 6:45 pm" to c("set_alarm", "time" to "18:45"),
            "alarm 12am" to c("set_alarm", "time" to "00:00"),
            "alarm 12pm" to c("set_alarm", "time" to "12:00"),
            "alarm 18:30" to c("set_alarm", "time" to "18:30"),
            "alarm 25:00" to null,
            "play" to c("media", "action" to "play"),
            "pause" to c("media", "action" to "pause"),
            "next" to c("media", "action" to "next"),
            "previous song" to c("media", "action" to "previous"),
            "flashlight on" to c("flashlight", "state" to "on"),
            "torch off" to c("flashlight", "state" to "off"),
            "note Buy Milk" to c("note", "text" to "Buy Milk"),
            "search kotlin flows" to c("web_search", "query" to "kotlin flows"),
            "google weather delhi" to c("web_search", "query" to "weather delhi"),
            "navigate to office" to c("navigate", "destination" to "office"),
            "directions to airport" to c("navigate", "destination" to "airport"),
            "wifi settings" to c("open_settings", "page" to "wifi"),
            "battery settings" to c("open_settings", "page" to "battery"),
            "set a 5 min timer and play music" to
                (c("set_timer", "seconds" to "300") + c("media", "action" to "play")),
            "what's the capital of peru" to null,
            "open nonexistentapp" to null,
            "" to null,
            "timer 0 sec" to null,
            "play and nonsense" to null,
        )
        for ((input, expected) in cases) assertEquals(input, expected, p(input))
    }

    private fun at(now: String, input: String) =
        parser.parse(input, LocalDateTime.parse("2026-12-14T$now"))

    @Test fun ambiguousAlarmsUseNow() {
        val seven = c("set_alarm", "time" to "07:00")
        val nineteen = c("set_alarm", "time" to "19:00")
        assertEquals(seven, at("06:00", "alarm 7"))
        assertEquals(nineteen, at("09:00", "alarm 7"))
        assertEquals(nineteen, at("14:00", "alarm 7"))
        assertEquals(seven, at("21:00", "alarm 7"))
        assertEquals(c("set_alarm", "time" to "00:00"), at("14:00", "alarm 12"))
        assertEquals(c("set_alarm", "time" to "18:45"), at("14:00", "set an alarm for 6:45"))
        assertEquals(seven, at("14:00", "wake me at 7"))
        assertEquals(seven, at("21:00", "wake me up at 7"))
        assertEquals(c("set_alarm", "time" to "00:00"), at("14:00", "alarm 0"))
        assertEquals(c("set_alarm", "time" to "13:00"), at("14:00", "alarm 13"))
    }

    @Test fun invalidTimesAndHugeTimers() {
        for (i in listOf("alarm 7:60", "alarm 0am", "alarm 13pm", "timer 99999999999999999999 hr", "timer 9999999999 hr")) {
            assertNull(i, p(i))
        }
    }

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
