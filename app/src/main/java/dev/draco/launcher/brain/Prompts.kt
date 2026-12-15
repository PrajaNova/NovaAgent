package dev.draco.launcher.brain

import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.ToolSpec
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Prompts for the phone brain (Qwen3 1.7B). Kept short: every character costs context and first-token time.
 * English only (owner 2026-12-15: Qwen 1.7B's Hindi quality is too low).
 */
object Prompts {
    private val WHEN = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy, HH:mm", Locale.ENGLISH)

    /** Chat system prompt, plus Qwen3's own `# Tools` block for [tools] (omitted when there are none). */
    fun system(now: LocalDateTime, tools: List<ToolSpec> = emptyList()): String {
        val chat = """
            You are Draco, the assistant built into this Android phone's home screen. You run on the phone itself.
            Keep answers short: one to three sentences unless the user asks for more. Use plain text.
            Always reply in English, even if the user writes in another language.
            ${if (tools.isEmpty()) NO_TOOLS else WITH_TOOLS}
            If you don't know something, say so. Don't make up facts about the user or their phone.
            Now: ${WHEN.format(now)}.
        """.trimIndent()
        if (tools.isEmpty()) return chat
        // The shape of Qwen3's chat-template tools block (parsed on the phone in the speed test), minus the
        // {"type":"function"} wrapper, "type":"object", string types and spaces to save context.
        val hints = if (tools.any { it.name == "find_files" }) "\n" + FILE_HINTS else ""
        return chat + hints + "\n\n# Tools\n\nFunction signatures are within <tools></tools> XML tags:\n<tools>\n" +
            tools.joinToString("\n") { schema(it) } +
            "\n</tools>\n\nTo call a function, return a json object with the function name and arguments " +
            "within <tool_call></tool_call> XML tags:\n<tool_call>\n" +
            "{\"name\": <function-name>, \"arguments\": <args-json-object>}\n</tool_call>"
    }

    /**
     * The tools offered for [text] (the user's words): [CORE_TOOLS] plus those its keywords point at, the
     * keyword-matched first (so a budget cap drops core tools before asked-for ones), in registry order.
     */
    fun toolsFor(specs: List<ToolSpec>, text: String): List<ToolSpec> {
        val wanted = INTENTS.filter { (words, _) -> words.containsMatchIn(text) }.flatMap { it.second }.toSet()
        return specs.filter { it.name in wanted } + specs.filter { it.name in CORE_TOOLS && it.name !in wanted }
    }

    /** One tool as compact JSON schema. Param descriptions only where the name alone isn't enough. */
    fun schema(spec: ToolSpec): String {
        val props = spec.params.associate { p ->
            p.name to JsonObject(
                buildMap {
                    // Every value is a string except integers; "type":"string" is left out to save context.
                    if (p.type == ParamType.INT) put("type", JsonPrimitive("integer"))
                    if (p.type == ParamType.TIME_HHMM || p.type == ParamType.DATETIME || p.name in UNCLEAR_PARAMS) {
                        put("description", JsonPrimitive(p.description))
                    }
                    if (p.type == ParamType.ENUM) put("enum", JsonArray(p.enumValues.map { JsonPrimitive(it) }))
                },
            )
        }
        val required = spec.params.filter { it.required }.map { JsonPrimitive(it.name) }
        val params = buildMap {
            put("properties", JsonObject(props))
            if (required.isNotEmpty()) put("required", JsonArray(required))
        }
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(spec.name),
                "description" to JsonPrimitive(spec.description),
                "parameters" to JsonObject(params),
            ),
        ).toString()
    }

    private val CORE_TOOLS = setOf("open_app", "set_alarm", "set_timer", "web_search")

    /** Names whose meaning or format isn't obvious to the model, so their description is kept. */
    private val UNCLEAR_PARAMS = setOf("who", "path", "query", "folder")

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
    private val FILE_HINTS = """
        Files: for photos, images, screenshots, PDFs, documents, videos or music, call find_files with "kind" set. Leave out "query" unless the user gave words from the file name; file names look like IMG_1234.jpg or Screenshot_20261215.jpg, so words like "photo" or "image" are not names. Leave out "folder" unless the user named one.
        The files found are shown to the user as cards, so never copy file names or paths into your reply: say in one short sentence how many you found.
        To open or show a file, call find_files, then call open_file with the first path in its result (the newest).
        Example, user: show my screenshots
        <tool_call>
        {"name": "find_files", "arguments": {"kind": "screenshot"}}
        </tool_call>
        Example, user: open my latest photo
        <tool_call>
        {"name": "find_files", "arguments": {"kind": "image"}}
        </tool_call>
        and after the result:
        <tool_call>
        {"name": "open_file", "arguments": {"path": "/storage/emulated/0/DCIM/Camera/IMG_1234.jpg"}}
        </tool_call>
    """.trimIndent()
}
