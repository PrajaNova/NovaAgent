package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.content.Intent
import android.provider.CalendarContract
import dev.nova.agent.agent.ParamSpec
import dev.nova.agent.agent.ParamType
import java.time.ZoneId

object AddEvent : AgentTool {
    override val spec = ToolSpec(
        "add_event", "Add an event to the calendar.",
        listOf(
            str("title", "Event title"),
            ParamSpec("start", ParamType.DATETIME, "Start as yyyy-MM-ddTHH:mm local time"),
            ParamSpec("end", ParamType.DATETIME, "End as yyyy-MM-ddTHH:mm local time", false),
            str("location", "Event location", false),
        ),
    )
    override val triggers = words("calendar", "event", "meeting", "appointment", "schedule")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val a = call.args
        val title = a.getValue("title")
        val start = LocalDateTime.parse(a.getValue("start"))
        val end = a["end"]?.let { LocalDateTime.parse(it) }?.takeIf { it.isAfter(start) } ?: start.plusHours(1)
        val intent = Intent(Intent.ACTION_INSERT, CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, title)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, millis(start))
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, millis(end))
        a["location"]?.let { intent.putExtra(CalendarContract.Events.EVENT_LOCATION, it) }
        return env.intentStep(intent, ToolTexts.eventDesc(title), ToolTexts.eventDone(title))
    }

    private fun millis(t: LocalDateTime) = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
}
