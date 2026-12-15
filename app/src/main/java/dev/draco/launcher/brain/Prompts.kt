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
        return chat + "\n\n# Tools\n\nFunction signatures are within <tools></tools> XML tags:\n<tools>\n" +
            tools.joinToString("\n") { schema(it) } +
            "\n</tools>\n\nTo call a function, return a json object with the function name and arguments " +
            "within <tool_call></tool_call> XML tags:\n<tool_call>\n" +
            "{\"name\": <function-name>, \"arguments\": <args-json-object>}\n</tool_call>"
    }

    /** One tool as compact JSON schema. */
    fun schema(spec: ToolSpec): String {
        val props = spec.params.associate { p ->
            p.name to JsonObject(
                buildMap {
                    // Every value is a string except integers; "type":"string" is left out to save context.
                    if (p.type == ParamType.INT) put("type", JsonPrimitive("integer"))
                    put("description", JsonPrimitive(p.description))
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

    private const val NO_TOOLS =
        "You can't change settings or use apps yet; if asked, say so in one line and suggest how the user can do it."
    private const val WITH_TOOLS =
        "Use a tool below when the user asks for something it can do; otherwise just answer. " +
            "One tool at a time. Never say an action is done until its tool result says so."
}
