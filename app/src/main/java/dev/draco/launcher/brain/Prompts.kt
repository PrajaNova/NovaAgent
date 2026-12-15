package dev.draco.launcher.brain

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Prompts for the phone brain (Qwen3 1.7B). Kept short: every character costs context and first-token time. */
object Prompts {
    private val WHEN = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)

    /** Chat system prompt. No tools yet (Task 4 appends the tool schema). */
    fun system(now: LocalDateTime): String =
        """
        You are Draco, the assistant built into this Android phone's home screen. You run on the phone itself.
        Keep answers short: one to three sentences unless the user asks for more. Use plain text.
        Reply in the same language the user writes in: Hindi in Devanagari gets Hindi, Hinglish (Hindi in Latin letters) gets Hinglish, English gets English.
        You can't change settings or use apps yet; if asked, say so in one line and suggest how the user can do it.
        If you don't know something, say so. Don't make up facts about the user or their phone.
        Now: ${WHEN.format(now)}.
        """.trimIndent()
}
