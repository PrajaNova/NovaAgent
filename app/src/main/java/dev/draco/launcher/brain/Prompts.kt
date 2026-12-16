package dev.draco.launcher.brain

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.tools.ALL_TOOLS
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Prompts for the phone brain. Kept short: every character costs context and first-token time.
 * English only (owner 2026-12-15: small on-device models' non-English quality is too low).
 */
object Prompts {
    private val WHEN = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)

    /** Chat system prompt. The tools themselves are described by the engine; [tools] only picks the wording. */
    fun system(
        now: LocalDateTime,
        tools: List<ToolSpec> = emptyList(),
    ): String {
        val chat = """
            You are Draco, the assistant built into this Android phone's home screen. You run on the phone itself.
            Keep answers short: one to three sentences unless the user asks for more. Use plain text.
            Always reply in English, even if the user writes in another language.
            ${if (tools.isEmpty()) NO_TOOLS else WITH_TOOLS}
            If you don't know something, say so. Don't make up facts about the user or their phone.
            Now: ${WHEN.format(now)}.
        """.trimIndent()
        if (tools.isEmpty()) return chat
        val hints = if (tools.any { it.name == "find_files" }) "\n" + fileHints() else ""
        return chat + hints
    }

    /**
     * The tools offered for [text] (the user's words): [CORE_TOOLS] plus those its keywords point at, the
     * keyword-matched first (so a budget cap drops core tools before asked-for ones), in registry order.
     */
    fun toolsFor(specs: List<ToolSpec>, text: String): List<ToolSpec> {
        val wanted = ALL_TOOLS.filter { it.triggers?.containsMatchIn(text) == true }.map { it.spec.name }.toSet()
        return specs.filter { it.name in wanted } + specs.filter { it.name in CORE_TOOLS && it.name !in wanted }
    }

    // ponytail: English keyword prefixes only (each tool's `triggers`); a miss just means the tool isn't offered this turn.
    private val CORE_TOOLS = ALL_TOOLS.filter { it.core }.map { it.spec.name }.toSet()

    private const val NO_TOOLS =
        "You can't change settings or use apps yet; if asked, say so in one line and suggest how the user can do it."
    // Small models drift into "Let me know how I can help" instead of acting; these rules are blunt on purpose.
    private const val WITH_TOOLS =
        "When a tool below can do what the user asks, call it right away. Don't ask what they mean, don't " +
            "describe what you would do, and never say \"let me\" without calling the tool. If no tool fits, " +
            "just answer. Answer facts you know and do arithmetic yourself, with no tool. For places or directions use " +
            "navigate, not web_search. One tool at a time. Never say an action is done until its tool result says so."

    /** Only when find_files is offered. Found files show as cards the user can tap. */
    private fun fileHints(): String = listOf(
        "Files: for photos, images, screenshots, PDFs, documents, videos or music, call find_files with \"kind\" set. Leave out \"query\" unless the user gave words from the file name; file names look like IMG_1234.jpg or Screenshot_20261215.jpg, so words like \"photo\" or \"image\" are not names. Leave out \"folder\" unless the user named one.",
        "The files found are shown to the user as cards, so never copy file names or paths into your reply: say in one short sentence how many you found.",
        "To open or show a file, call find_files, then call open_file with the first path in its result (the newest).",
        "Example, user: show my screenshots -> call find_files with kind=screenshot.",
        "Example, user: open my latest photo -> call find_files with kind=image, then open_file with the first path from the result.",
    ).joinToString("\n")
}
