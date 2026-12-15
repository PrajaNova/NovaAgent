package dev.draco.launcher.brain.dialect

import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.brain.ThinkFilter
import dev.draco.launcher.brain.ToolCallFilter
import dev.draco.launcher.brain.ToolCallParser
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/** Prompt dialect for Gemma 4 (`<|tool>declaration:…<tool|>`, `<|tool_call>`, `<|tool_response>`, `<|channel>`). */
data object GemmaDialect : PromptDialect {
    private const val QUOTE = "<|\"|>"
    private val NAME_RE = Regex("[A-Za-z0-9_.-]+")
    private val FORMAT_NUMBER_RE = Regex("-?(0|[1-9]\\d*)(\\.\\d+)?")
    private val PARSE_NUMBER_RE = Regex("-?\\d+(\\.\\d+)?")

    override fun toolBlock(tools: List<ToolSpec>): String =
        tools.joinToString("\n") { declaration(it) }

    private fun declaration(spec: ToolSpec): String {
        val props = spec.params.joinToString(",") { p ->
            val type = if (p.type == ParamType.INT) "INTEGER" else "STRING"
            val fields = buildList {
                add("description:${q(p.description)}")
                if (p.type == ParamType.ENUM) add("enum:[${p.enumValues.joinToString(",") { q(it) }}]")
                add("type:${q(type)}")
            }.joinToString(",")
            "${p.name}:{$fields}"
        }
        val req = spec.params.filter { it.required }
        val params = buildList {
            add("properties:{$props}")
            if (req.isNotEmpty()) add("required:[${req.joinToString(",") { q(it.name) }}]")
            add("type:${q("OBJECT")}")
        }.joinToString(",")
        return "<|tool>declaration:${spec.name}{description:${q(spec.description)},parameters:{$params}}<tool|>"
    }

    override fun formatCall(call: ToolCall): String {
        val args = call.args.entries.joinToString(",") { (k, v) -> "$k:${formatScalar(v)}" }
        return "<|tool_call>call:${call.tool}{$args}<tool_call|>"
    }

    override fun wrapResult(tool: String, text: String): String =
        "<|tool_response>response:$tool{value:${q(text)}}<tool_response|>"

    override fun callFilter(): ToolCallFilter =
        ToolCallFilter(open = "<|tool_call>", close = "<tool_call|>", bareJson = false)

    override fun thinkFilter(): ThinkFilter =
        ThinkFilter(openTag = "<|channel>", closeTag = "<channel|>", releaseUnclosed = true)

    override fun fakeResultFilter(): ThinkFilter =
        ThinkFilter(openTag = "<|tool_response>", closeTag = "<tool_response|>", releaseUnclosed = false)

    override fun parseCall(body: String): ToolCall? {
        val raw = body.trim()
        if (raw.isEmpty() || raw.length > ToolCallParser.MAX_CALL_CHARS) return null
        if (raw.startsWith("{")) return ToolCallParser.parse(raw)

        val s = if (raw.startsWith("call:")) raw.substring(5).trimStart() else raw
        val brace = s.indexOf('{')
        if (brace <= 0) return null
        val name = s.substring(0, brace).trim()
        if (!NAME_RE.matches(name)) return null

        var i = skipWs(s, brace + 1)
        if (i >= s.length) return null
        if (s[i] == '}') {
            return if (skipWs(s, i + 1) == s.length) ToolCall(name, emptyMap()) else null
        }

        val out = LinkedHashMap<String, String>()
        val seenKeys = HashSet<String>()
        while (true) {
            i = skipWs(s, i)
            val colon = s.indexOf(':', i)
            if (colon <= i) return null
            val key = s.substring(i, colon).trim()
            if (!NAME_RE.matches(key) || !seenKeys.add(key)) return null
            i = skipWs(s, colon + 1)
            if (i >= s.length) return null

            when {
                s.startsWith(QUOTE, i) -> {
                    val start = i + QUOTE.length
                    val end = s.indexOf(QUOTE, start)
                    if (end < 0) return null
                    out[key] = s.substring(start, end)
                    i = end + QUOTE.length
                }
                s[i] == '"' -> {
                    val end = jsonStringEnd(s, i) ?: return null
                    val decoded = try {
                        (Json.parseToJsonElement(s.substring(i, end + 1)) as? JsonPrimitive)?.content
                    } catch (_: SerializationException) {
                        null
                    } catch (_: IllegalArgumentException) {
                        null
                    } ?: return null
                    out[key] = decoded
                    i = end + 1
                }
                s[i] == '{' || s[i] == '[' -> return null
                else -> {
                    val start = i
                    while (i < s.length && s[i] != ',' && s[i] != '}') i++
                    val token = s.substring(start, i).trim()
                    when {
                        token == "null" -> Unit
                        token == "true" || token == "false" || PARSE_NUMBER_RE.matches(token) -> out[key] = token
                        else -> return null
                    }
                }
            }

            i = skipWs(s, i)
            if (i >= s.length) return null
            when (s[i]) {
                ',' -> i++
                '}' -> {
                    i++
                    break
                }
                else -> return null
            }
        }
        return if (skipWs(s, i) == s.length) ToolCall(name, out) else null
    }

    private fun q(text: String): String = "$QUOTE$text$QUOTE"

    private fun formatScalar(v: String): String =
        if (v == "true" || v == "false" || FORMAT_NUMBER_RE.matches(v)) v else q(v)

    private fun skipWs(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) i++
        return i
    }

    private fun jsonStringEnd(s: String, start: Int): Int? {
        var i = start + 1
        while (i < s.length) {
            when (s[i]) {
                '"' -> return i
                '\\' -> i += 2
                else -> i++
            }
        }
        return null
    }
}
