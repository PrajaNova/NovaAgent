package dev.draco.launcher.agent.nano

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Builds the Nano prompt and parses its JSON reply. Validation is the router's job. */
object NanoPrompt {
    private val json = Json { ignoreUnknownKeys = true }
    private val dateFmt = DateTimeFormatter.ofPattern("yyyy-MM-dd", Locale.ROOT)
    private val timeFmt = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
    private val dayFmt = DateTimeFormatter.ofPattern("EEEE", Locale.ENGLISH)

    fun build(
        registry: ToolRegistry,
        input: String,
        now: LocalDateTime,
        history: List<ChatTurn> = emptyList(),
    ): String = buildString {
        appendLine("You control an Android phone. Choose tools to fulfil the request, or answer briefly.")
        appendLine("Tools:")
        registry.specs.forEach { s ->
            appendLine("${s.name}(${s.params.joinToString(", ") { describe(it) }}) - ${s.description}")
        }
        appendLine("Today is ${dayFmt.format(now)}, ${dateFmt.format(now)}, time ${timeFmt.format(now)}.")
        appendLine("Reply with ONLY JSON in exactly one of these shapes, no other text:")
        appendLine("""{"calls":[{"tool":"<name>","args":{"<param>":"<value>"}}]}""")
        appendLine("""{"answer":"<text>"}""")
        appendLine("All arg values are strings. Answers are at most 3 sentences.")
        val turns = history.filter { it.text.isNotBlank() }
        if (turns.isNotEmpty()) {
            appendLine("Conversation so far:")
            turns.forEach { turn ->
                append(if (turn.fromUser) "User: " else "Assistant: ")
                appendLine(turn.text)
            }
        }
        append("Request: ").append(input)
    }

    private fun describe(p: ParamSpec): String {
        val t = when (p.type) {
            ParamType.STRING -> "string"
            ParamType.INT -> "int"
            ParamType.TIME_HHMM -> "HH:mm"
            ParamType.DATETIME -> "yyyy-MM-ddTHH:mm"
            ParamType.ENUM -> p.enumValues.joinToString("|")
        }
        return "${p.name}:$t${if (p.required) "" else "?"}"
    }

    fun parse(raw: String): ModelReply {
        val obj = firstJsonObject(raw) ?: return ModelReply.Invalid("no JSON object")

        (obj["answer"] as? JsonPrimitive)?.takeIf { it.isString }?.let { return ModelReply.Answer(it.content) }

        val arr = obj["calls"] as? JsonArray ?: return ModelReply.Invalid("unknown shape")
        if (arr.isEmpty()) return ModelReply.Invalid("empty calls")
        val calls = arr.map { el ->
            val c = el as? JsonObject ?: return ModelReply.Invalid("bad call")
            val tool = (c["tool"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: return ModelReply.Invalid("missing tool")
            val args = when (val a = c["args"]) {
                null, JsonNull -> JsonObject(emptyMap())
                is JsonObject -> a
                else -> return ModelReply.Invalid("bad args")
            }
            ToolCall(
                tool,
                args.filterValues { it !is JsonNull }
                    .mapValues { (_, v) -> scalar(v) ?: return ModelReply.Invalid("nested arg") },
            )
        }
        return ModelReply.Calls(calls)
    }

    /** First balanced top-level `{...}` (string/escape aware) that parses as a JSON object. */
    private fun firstJsonObject(raw: String): JsonObject? {
        val text = raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```")
        var from = text.indexOf('{')
        while (from >= 0) {
            val end = balancedEnd(text, from)
            if (end > 0) {
                val parsed = try {
                    json.parseToJsonElement(text.substring(from, end + 1)) as? JsonObject
                } catch (e: Exception) {
                    null
                }
                if (parsed != null) return parsed
            }
            from = text.indexOf('{', from + 1)
        }
        return null
    }

    private fun balancedEnd(t: String, start: Int): Int {
        var depth = 0
        var inStr = false
        var i = start
        while (i < t.length) {
            val c = t[i]
            if (inStr) {
                if (c == '\\') i++ else if (c == '"') inStr = false
            } else when (c) {
                '"' -> inStr = true
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
            i++
        }
        return -1
    }

    private fun scalar(v: JsonElement): String? = (v as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content
}
