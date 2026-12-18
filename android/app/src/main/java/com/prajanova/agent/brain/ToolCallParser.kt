package com.prajanova.agent.brain

import com.prajanova.agent.agent.ToolCall
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Parses one Qwen tool call, the JSON inside `<tool_call>…</tool_call>`: exactly
 * `{"name": "<tool>", "arguments": {<scalar args>}}`. Anything else is null and is never executed:
 * - strict JSON (no lenient parsing, no trailing commas or comments), at most [MAX_CALL_CHARS];
 * - duplicate keys at any depth (a model or prompt injection could hide a second value);
 * - extra top-level keys, non-string name, non-object arguments, nested or array argument values.
 * Null argument values are dropped (optional args). Validity against the tool's
 * spec is checked later by `ToolRegistry.validate`.
 */
object ToolCallParser {
    const val MAX_CALL_CHARS = 4_000

    /** The default [Json] is strict: no lenient parsing, trailing commas or comments. */
    private val json = Json

    fun parse(text: String): ToolCall? {
        val raw = text.trim()
        if (raw.isEmpty() || raw.length > MAX_CALL_CHARS) return null
        val obj = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        if (obj.keys != setOf("name", "arguments") || hasDuplicateKeys(raw)) return null
        val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: return null
        val args = obj["arguments"] as? JsonObject ?: return null
        val out = LinkedHashMap<String, String>(args.size)
        for ((k, v) in args) {
            if (v is JsonNull) continue
            out[k] = (v as? JsonPrimitive)?.content ?: return null
        }
        return ToolCall(name, out)
    }

    /** True when any object in [raw] (already valid JSON) repeats a key, comparing decoded key text. */
    fun hasDuplicateKeys(raw: String): Boolean {
        // One entry per open container: a key set for objects, null for arrays.
        val stack = ArrayList<MutableSet<String>?>()
        var expectKey = false
        var i = 0
        while (i < raw.length) {
            when (raw[i]) {
                '{' -> {
                    stack.add(HashSet())
                    expectKey = true
                }
                '[' -> {
                    stack.add(null)
                    expectKey = false
                }
                '}', ']' -> {
                    stack.removeAt(stack.size - 1)
                    expectKey = false
                }
                ',' -> expectKey = stack.lastOrNull() != null
                '"' -> {
                    val end = stringEnd(raw, i)
                    if (expectKey) {
                        val key = (json.parseToJsonElement(raw.substring(i, end + 1)) as JsonPrimitive).content
                        if (!stack.last()!!.add(key)) return true
                        expectKey = false
                    }
                    i = end
                }
            }
            i++
        }
        return false
    }

    /** Index of the closing quote of the string literal starting at [start]. */
    private fun stringEnd(raw: String, start: Int): Int {
        var i = start + 1
        while (raw[i] != '"') i += if (raw[i] == '\\') 2 else 1
        return i
    }
}

/**
 * Hides tool-call markup from a streamed reply (fed after [ThinkFilter]), with state across chunks:
 * - Text that could be the start of [open] is held until the next chunk decides it.
 * - The first complete [open]…[close] body is kept in [call]; once a call starts, everything after it
 *   is hidden (a model often invents the result). A stray [close] is dropped.
 * - When [bareJson] is true, a reply whose first visible character is `{` is held whole: at [flush] it
 *   is a bare-JSON call if it parses as one, hidden if it looks like a broken call (has `"name"`),
 *   else released as text.
 * - [sawCall] is true once any call markup (complete, broken or unclosed) was seen.
 */
class ToolCallFilter(
    private val open: String = "<tool_call>",
    private val close: String = "</tool_call>",
    private val bareJson: Boolean = true,
) {
    private val buf = StringBuilder()
    private var started = false
    private var bare = false
    private var inCall = false

    var call: String? = null
        private set
    var sawCall = false
        private set

    fun feed(chunk: String): String {
        buf.append(chunk)
        val out = StringBuilder()
        while (true) {
            if (!started) {
                val first = buf.indexOfFirst { !it.isWhitespace() }
                if (first < 0) break
                started = true
                bare = bareJson && buf[first] == '{'
            }
            if (bare) {
                // Too long to be a call: it's text after all.
                if (buf.length > ToolCallParser.MAX_CALL_CHARS) bare = false else break
            }
            if (inCall) {
                val end = buf.indexOf(close)
                if (end < 0) {
                    // Hold only what could still be the closing tag; an over-long body can't be a call.
                    if (buf.length > ToolCallParser.MAX_CALL_CHARS) buf.delete(0, buf.length - close.length)
                    break
                }
                if (call == null && end <= ToolCallParser.MAX_CALL_CHARS) call = buf.substring(0, end).trim()
                buf.delete(0, end + close.length)
                inCall = false
                continue
            }
            val openIdx = buf.indexOf(open)
            val strayIdx = buf.indexOf(close)
            when {
                strayIdx >= 0 && (openIdx < 0 || strayIdx < openIdx) -> {
                    visible(out, buf.substring(0, strayIdx))
                    buf.delete(0, strayIdx + close.length)
                }
                openIdx >= 0 -> {
                    visible(out, buf.substring(0, openIdx))
                    buf.delete(0, openIdx + open.length)
                    inCall = true
                    sawCall = true
                }
                else -> {
                    val keep = maxOf(partialSuffix(open), partialSuffix(close))
                    visible(out, buf.substring(0, buf.length - keep))
                    buf.delete(0, buf.length - keep)
                    break
                }
            }
        }
        return out.toString()
    }

    fun flush(): String {
        val rest = buf.toString()
        buf.setLength(0)
        return when {
            inCall -> "" // unclosed call: never shown, never run
            bare -> {
                bare = false
                when {
                    ToolCallParser.parse(rest) != null -> {
                        call = rest.trim()
                        sawCall = true
                        ""
                    }
                    rest.contains("\"name\"") -> {
                        sawCall = true
                        ""
                    }
                    else -> rest
                }
            }
            sawCall -> ""
            else -> rest
        }
    }

    private fun visible(out: StringBuilder, text: String) {
        if (!sawCall) out.append(text)
    }

    /** Length of the longest suffix of [buf] that is a proper prefix of [tag]. */
    private fun partialSuffix(tag: String): Int {
        for (n in minOf(tag.length - 1, buf.length) downTo 1) {
            if ((0 until n).all { buf[buf.length - n + it] == tag[it] }) return n
        }
        return 0
    }
}
