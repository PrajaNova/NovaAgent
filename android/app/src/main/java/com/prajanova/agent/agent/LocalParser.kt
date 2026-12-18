package com.prajanova.agent.agent

import com.prajanova.agent.apps.AppEntry
import com.prajanova.agent.apps.AppSearch
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.Locale

/** No-AI command grammar. Returns null when the input is not recognised or any call is invalid. */
class LocalParser(
    private val apps: () -> List<AppEntry>,
    private val registry: ToolRegistry,
) {
    private class Rule(val re: Regex, val build: (MatchResult, LocalDateTime) -> List<ToolCall>?)

    fun parse(input: String, now: LocalDateTime): List<ToolCall>? {
        val text = input.trim().replace(WS, " ")
        if (text.isEmpty()) return null
        parseOne(text, now)?.let { return it }
        val parts = AND.split(text)
        if (parts.size < 2) return null
        val out = ArrayList<ToolCall>()
        for (part in parts) out += parseOne(part.trim(), now) ?: return null
        return out.takeIf { calls -> calls.isNotEmpty() && calls.all { registry.validate(it) == null } }
    }

    private fun parseOne(text: String, now: LocalDateTime): List<ToolCall>? {
        for (rule in rules) {
            val m = rule.re.matchEntire(text) ?: continue
            val calls = rule.build(m, now) ?: continue
            if (calls.all { registry.validate(it) == null }) return calls
        }
        return bareApp(text)
    }

    private fun bareApp(name: String): List<ToolCall>? {
        val top = AppSearch.filter(name, apps()).firstOrNull() ?: return null
        return if (top.tier == AppSearch.EXACT) one("open_app", "name" to top.app.label) else null
    }

    private fun openApp(name: String): List<ToolCall>? {
        val top = AppSearch.filter(name, apps()).firstOrNull() ?: return null
        return if (top.tier <= AppSearch.PREFIX) one("open_app", "name" to top.app.label) else null
    }

    private val rules: List<Rule> = listOf(
        Rule(SETTINGS) { it, _ -> one("open_settings", "page" to it.groupValues[1].lowercase().replace("wi-fi", "wifi")) },
        Rule(MEDIA) { m, _ ->
            val w = m.groupValues[1].lowercase()
            val action = when {
                w == "play" || w == "resume" -> "play"
                w == "pause" || w == "stop" -> "pause"
                w == "next" || w == "skip" -> "next"
                else -> "previous"
            }
            one("media", "action" to action)
        },
        Rule(FLASH_A) { it, _ -> one("flashlight", "state" to it.groupValues[2].lowercase()) },
        Rule(FLASH_B) { it, _ -> one("flashlight", "state" to it.groupValues[1].lowercase()) },
        Rule(TIMER_A) { it, _ -> duration(it.groupValues[1]) },
        Rule(TIMER_B) { it, _ -> duration(it.groupValues[1]) },
        Rule(ALARM_A) { it, now -> alarm(it, now, false) },
        Rule(ALARM_B) { it, now -> alarm(it, now, true) },
        Rule(CALL) { it, _ -> one("phone_call", "who" to it.groupValues[1].trim()) },
        Rule(MESSAGE) { it, _ -> one("message", "who" to it.groupValues[1], "text" to it.groupValues[2].trim()) },
        Rule(NOTE) { it, _ -> one("note", "text" to it.groupValues[1].trim()) },
        Rule(SEARCH) { it, _ -> one("web_search", "query" to it.groupValues[1].trim()) },
        Rule(NAVIGATE) { it, _ -> one("navigate", "destination" to it.groupValues[1].trim()) },
        Rule(OPEN) { it, _ -> openApp(it.groupValues[1]) },
    )

    private fun duration(s: String): List<ToolCall>? {
        var total = 0L
        var pos = 0
        for (m in DUR_PART.findAll(s)) {
            if (m.range.first != pos) return null
            pos = m.range.last + 1
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = when (m.groupValues[2].first().lowercaseChar()) {
                'h' -> 3600L
                'm' -> 60L
                else -> 1L
            }
            total = try {
                Math.addExact(total, Math.multiplyExact(n, unit))
            } catch (_: ArithmeticException) {
                return null
            }
            if (total > Int.MAX_VALUE) return null
        }
        if (pos != s.length || total <= 0) return null
        return one("set_timer", "seconds" to total.toString())
    }

    private fun alarm(m: MatchResult, now: LocalDateTime, wakeMe: Boolean): List<ToolCall>? {
        var h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].ifEmpty { "0" }.toIntOrNull() ?: return null
        val ap = m.groupValues[3].lowercase()
        if (min !in 0..59) return null
        if (ap.isNotEmpty()) {
            if (h !in 1..12) return null
            h = h % 12 + if (ap == "pm") 12 else 0
        } else if (h !in 0..23) {
            return null
        } else if (h in 1..12 && !wakeMe) {
            val am = nextOccurrence(now, LocalTime.of(h % 12, min))
            val pm = nextOccurrence(now, LocalTime.of(h % 12 + 12, min))
            h = if (pm.isBefore(am)) h % 12 + 12 else h % 12
        } else if (h == 12 && wakeMe) {
            h = 0
        }
        return one("set_alarm", "time" to String.format(Locale.ROOT, "%02d:%02d", h, min))
    }

    private fun nextOccurrence(now: LocalDateTime, t: LocalTime): LocalDateTime {
        val today = now.toLocalDate().atTime(t)
        return if (today.isAfter(now)) today else today.plusDays(1)
    }

    private fun one(tool: String, vararg args: Pair<String, String>) = listOf(ToolCall(tool, mapOf(*args)))

    private companion object {
        val I = RegexOption.IGNORE_CASE
        val WS = Regex("\\s+")
        val AND = Regex("\\s+and\\s+", I)
        const val PAGES = "wifi|wi-fi|bluetooth|display|battery|sound|apps|notifications|location|data"
        const val TIME = "(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm)?"
        const val DUR = "((?:\\d+\\s*(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\s*)+)"

        val SETTINGS = Regex("(?:open\\s+)?($PAGES)\\s+settings?", I)
        val MEDIA = Regex(
            "(play|resume|pause|stop|next|skip|previous|prev)(?:\\s+(?:the\\s+)?(?:music|song|track|media))?", I,
        )
        val FLASH_A = Regex("(?:turn\\s+)?(flashlight|torch)\\s+(on|off)", I)
        val FLASH_B = Regex("turn\\s+(on|off)\\s+(?:the\\s+)?(?:flashlight|torch)", I)
        val TIMER_A = Regex("(?:set\\s+)?(?:a\\s+)?timer(?:\\s+for)?\\s+$DUR", I)
        val TIMER_B = Regex("set\\s+(?:a\\s+)?$DUR\\s*timer", I)
        val DUR_PART = Regex("(\\d+)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\s*", I)
        val ALARM_A = Regex("(?:set\\s+)?(?:an?\\s+)?alarm(?:\\s+(?:for|at))?\\s+$TIME", I)
        val ALARM_B = Regex("wake\\s+me(?:\\s+up)?\\s+(?:at|by)\\s+$TIME", I)
        val CALL = Regex("(?:call|dial|phone)\\s+(.+)", I)
        val MESSAGE = Regex("(?:text|message|sms)\\s+(\\S+)\\s+(.+)", I)
        val NOTE = Regex("note[:\\s]\\s*(.+)", I)
        val SEARCH = Regex("(?:search(?:\\s+for)?|google)\\s+(.+)", I)
        val NAVIGATE = Regex("(?:navigate(?:\\s+to)?|directions\\s+to|take\\s+me\\s+to)\\s+(.+)", I)
        val OPEN = Regex("(?:open|launch|start)\\s+(.+)", I)
    }
}
