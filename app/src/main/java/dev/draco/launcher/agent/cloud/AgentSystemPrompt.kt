package dev.draco.launcher.agent.cloud

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** System prompt shared by the cloud backends. */
object AgentSystemPrompt {
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH)

    fun text(now: LocalDateTime): String =
        "You are the agent in a phone launcher on the user's Android phone. " +
            "Use the tools for any action on the phone. " +
            "Never invent phone numbers; pass contact names exactly as the user wrote them. " +
            "When no tool fits, answer in plain text (no markdown) in at most 3 sentences. " +
            "The current local date and time is ${dayFmt.format(now)}, ${dateFmt.format(now)}, ${timeFmt.format(now)}."
}
