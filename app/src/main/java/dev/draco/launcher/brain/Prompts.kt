package dev.draco.launcher.brain

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.brain.dialect.PromptDialect
import dev.draco.launcher.brain.dialect.QwenDialect
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Prompts for the phone brain. Kept short: every character costs context and first-token time.
 * English only (owner 2026-12-15: small on-device models' non-English quality is too low).
 */
object Prompts {
    private val WHEN = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)

    /** Chat system prompt, plus [dialect]'s tool block for [tools] (omitted when there are none). */
    fun system(
        now: LocalDateTime,
        tools: List<ToolSpec> = emptyList(),
        dialect: PromptDialect = QwenDialect,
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
        val hints = if (tools.any { it.name == "find_files" }) "\n" + fileHints(dialect) else ""
        return chat + hints + "\n\n" + dialect.toolBlock(tools)
    }

    /**
     * The tools offered for [text] (the user's words): [CORE_TOOLS] plus those its keywords point at, the
     * keyword-matched first (so a budget cap drops core tools before asked-for ones), in registry order.
     */
    fun toolsFor(specs: List<ToolSpec>, text: String): List<ToolSpec> {
        val wanted = INTENTS.filter { (words, _) -> words.containsMatchIn(text) }.flatMap { it.second }.toSet()
        return specs.filter { it.name in wanted } + specs.filter { it.name in CORE_TOOLS && it.name !in wanted }
    }

    /** One Qwen tool as compact JSON schema. */
    fun schema(spec: ToolSpec): String = QwenDialect.schema(spec)

    private val CORE_TOOLS = setOf("open_app", "set_alarm", "set_timer", "web_search")

    private fun words(vararg w: String) = Regex("\\b(${w.joinToString("|")})", RegexOption.IGNORE_CASE)

    // ponytail: English keyword prefixes only; a miss just means the tool isn't offered this turn. Upgrade to
    // a tiny classifier if Task 7 shows missed tools.
    private val INTENTS: List<Pair<Regex, List<String>>> = listOf(
        words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot") to
            listOf("find_files", "open_file", "read_file"),
        words("battery", "storage", "space", "charg", "temperature", "android version", "phone") to listOf("device_info"),
        words("wifi", "wi-fi", "bluetooth", "dark", "mobile data", "data", "airplane", "hotspot", "rotat", "turn on", "turn off", "switch") to
            listOf("toggle", "open_settings"),
        words("setting") to listOf("open_settings"),
        words("alarm", "wake") to listOf("set_alarm"),
        words("timer", "countdown") to listOf("set_timer"),
        words("call", "ring", "dial", "phone") to listOf("call"),
        words("text", "message", "sms", "whatsapp", "send") to listOf("message"),
        words("note", "jot", "write down") to listOf("note", "list_notes", "delete_note"),
        words("remind") to listOf("remind"),
        words("calendar", "event", "meeting", "appointment", "schedule") to listOf("add_event"),
        words("navigat", "direction", "route", "drive", "walk", "map", "take me", "go to") to listOf("navigate"),
        words("play", "pause", "music", "song", "track", "skip", "next", "previous", "resume") to listOf("media"),
        words("flashlight", "torch", "light") to listOf("flashlight"),
        words("search", "google", "look up", "web") to listOf("web_search"),
        words("open", "launch", "start", "app") to listOf("open_app"),
    )

    private const val NO_TOOLS =
        "You can't change settings or use apps yet; if asked, say so in one line and suggest how the user can do it."
    // Small models drift into "Let me know how I can help" instead of acting; these rules are blunt on purpose.
    private const val WITH_TOOLS =
        "When a tool below can do what the user asks, call it right away. Don't ask what they mean, don't " +
            "describe what you would do, and never say \"let me\" without calling the tool. If no tool fits, " +
            "just answer. One tool at a time. Never say an action is done until its tool result says so."

    /** Only when find_files is offered. Found files show as cards the user can tap. */
    private fun fileHints(dialect: PromptDialect): String = listOf(
        "Files: for photos, images, screenshots, PDFs, documents, videos or music, call find_files with \"kind\" set. Leave out \"query\" unless the user gave words from the file name; file names look like IMG_1234.jpg or Screenshot_20261215.jpg, so words like \"photo\" or \"image\" are not names. Leave out \"folder\" unless the user named one.",
        "The files found are shown to the user as cards, so never copy file names or paths into your reply: say in one short sentence how many you found.",
        "To open or show a file, call find_files, then call open_file with the first path in its result (the newest).",
        "Example, user: show my screenshots",
        dialect.formatCall(ToolCall("find_files", mapOf("kind" to "screenshot"))),
        "Example, user: open my latest photo",
        dialect.formatCall(ToolCall("find_files", mapOf("kind" to "image"))),
        "and after the result:",
        dialect.formatCall(ToolCall("open_file", mapOf("path" to "/storage/emulated/0/DCIM/Camera/IMG_1234.jpg"))),
    ).joinToString("\n")
}
