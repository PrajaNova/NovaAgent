package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Test

class RuleTextTest {
    private val now = LocalDateTime.parse("2026-12-24T09:00")
    private fun ms(t: String) = LocalDateTime.parse(t).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private val goodnight = ScheduledTask(request = "", time = "22:00", days = "daily", contact = "Mom", app = "whatsapp", action = "send_text", text = "Goodnight Mom ❤️")
    private val reply = ScheduledTask(request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp", action = "write_reply", note = "I'm asleep, I'll call in the morning", windowFrom = "22:00", windowTo = "08:00")
    private val brief = ScheduledTask(request = "Morning briefing", time = "07:00", days = "weekdays")

    @Test fun titles() {
        assertEquals("Send Mom: “Goodnight Mom ❤️”", RuleText.title(goodnight))
        assertEquals("Write a reply: I'm asleep, I'll call in the morning", RuleText.title(reply))
        assertEquals("Morning briefing", RuleText.title(brief))
        assertEquals("Reply: “Asleep”", RuleText.title(reply.copy(action = "send_text", text = "Asleep", note = "")))
    }

    @Test fun subtitles() {
        assertEquals("Every day at 22:00 · WhatsApp", RuleText.subtitle(goodnight))
        assertEquals("When Mom messages · 22:00–08:00", RuleText.subtitle(reply))
        assertEquals("Weekdays at 07:00 · Notification", RuleText.subtitle(brief))
        assertEquals("Every day at 21:00 · Ask me first", RuleText.subtitle(goodnight.copy(time = "21:00", mode = "ask_me")))
        assertEquals("When Mom messages", RuleText.subtitle(reply.copy(windowFrom = "", windowTo = "")))
        assertEquals("Every day at 18:00 · WhatsApp Boss", RuleText.subtitle(brief.copy(time = "18:00", days = "daily", deliver = "Boss")))
    }

    @Test fun lastRun() {
        assertEquals(null, RuleText.lastRun(goodnight, now))
        assertEquals("Last run: Today 07:00 · Completed", RuleText.lastRun(brief.copy(lastRunMs = ms("2026-12-24T07:00"), lastResult = "notified"), now))
        assertEquals("Last run: Yesterday 22:00 · Sent", RuleText.lastRun(goodnight.copy(lastRunMs = ms("2026-12-23T22:00"), lastResult = "sent"), now))
        assertEquals("Last run: 2 days ago · Sent", RuleText.lastRun(reply.copy(lastRunMs = ms("2026-12-22T23:10"), lastResult = "sent"), now))
        assertEquals("Last run: Yesterday 21:00 · Waiting for your tap", RuleText.lastRun(goodnight.copy(lastRunMs = ms("2026-12-23T21:00"), lastResult = "waiting for your tap"), now))
        assertEquals("Last run: Yesterday 22:00 · Failed", RuleText.lastRun(goodnight.copy(lastRunMs = ms("2026-12-23T22:00"), lastResult = "failed: phone was locked"), now))
    }

    @Test fun status() {
        assertEquals(RunStatus.Done, RunStatus.of("sent"))
        assertEquals(RunStatus.Done, RunStatus.of("notified"))
        assertEquals(RunStatus.Waiting, RunStatus.of("waiting for your tap"))
        assertEquals(RunStatus.Failed, RunStatus.of("failed: x"))
    }

    @Test fun historyHeader() {
        assertEquals("Mon · 22:00", RuleText.runHeader(ms("2026-12-21T22:00")))
    }
}
