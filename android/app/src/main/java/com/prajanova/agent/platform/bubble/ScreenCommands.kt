package com.prajanova.agent.platform.bubble

import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenRect
import java.util.Locale

sealed interface ScreenCommand {
    data class Scroll(val down: Boolean) : ScreenCommand
    data object Back : ScreenCommand
    data object Home : ScreenCommand
    data class Tap(val label: String) : ScreenCommand
    data class Type(val text: String) : ScreenCommand
    data class Search(val query: String) : ScreenCommand
    data class Open(val name: String) : ScreenCommand

    /** "Open the second video": the item at [index] from the top, or the last one when -1. */
    data class Nth(val index: Int) : ScreenCommand
}

/** Pure-Kotlin voice command parser, ordinal resolver, and screen-label matcher for the voice bubble. */
object ScreenCommands {
    private val WS = Regex("\\s+")
    private val TRAILING_PUNCT = Regex("[.,!?]+$")
    private val LEADING_PLEASE = Regex("^please(?:[\\s,]+)", RegexOption.IGNORE_CASE)
    private val TRAILING_PLEASE = Regex("(?:[\\s,]+please)+$", RegexOption.IGNORE_CASE)

    private val TYPE_RE = Regex("^(?:type|write)\\s+(.+)$", RegexOption.IGNORE_CASE)
    private val SCROLL_RE = Regex(
        "^(?:scroll(?:\\s+(down|up))?|page\\s+(down|up))(?:\\s+(?:a\\s+bit|a\\s+little|more))?$",
        RegexOption.IGNORE_CASE,
    )
    private val BACK_RE = Regex("^(?:go\\s+)?back$", RegexOption.IGNORE_CASE)
    private val HOME_RE = Regex("^(?:go\\s+home|home\\s+screen)$", RegexOption.IGNORE_CASE)
    private val TAP_RE = Regex(
        "^(?:tap|click|press|hit|select)\\s+(?:(?:on\\s+the|on|the)\\s+)?(.+?)(?:\\s+(?:button|icon|tab))?$",
        RegexOption.IGNORE_CASE,
    )
    private val SEARCH_RE = Regex("^search\\s+(?:for\\s+)?(.+)$", RegexOption.IGNORE_CASE)
    private val OPEN_RE = Regex("^(?:open|launch|start)\\s+(.+)$", RegexOption.IGNORE_CASE)

    private val SECOND_STEP = Regex(
        "\\b(?:and|then)\\b\\s+(?:(?:then|also|please)\\s+)*(?:tap|click|press|hit|select|open|launch|start|type|write|scroll|search|play|go|send)\\b",
        RegexOption.IGNORE_CASE,
    )
    private val ORDINAL_START = Regex(
        "^(?:the\\s+)?(?:first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth|last|\\d+(?:st|nd|rd|th))\\b",
        RegexOption.IGNORE_CASE,
    )

    private val NTH_RE = Regex(
        "^(?:tap|click|press|select|open|play|start|watch)\\s+(?:on\\s+)?(?:the\\s+)?([a-z]+|\\d+(?:st|nd|rd|th))\\s+" +
            "(?:video|result|item|one|song|link|post|message|chat|row|card|article|photo|picture|option|email|mail|app|playlist|channel)$",
        RegexOption.IGNORE_CASE,
    )
    private val ORDINALS = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")

    private val ORDINAL_PREFIX = Regex("^(?:tap|click|press|hit|select|pick|choose|open)\\s+(?:on\\s+)?")
    private val ORDINAL_DIGITS = Regex("^(?:the\\s+)?(?:number\\s+|#)?(\\d+)(?:st|nd|rd|th)?(?:\\s+one)?$")
    private val ORDINAL_WORDS = Regex("^(?:the\\s+)?(?:number\\s+)?([a-z]+)(?:\\s+one)?$")
    private val WORD_INDEX = mapOf(
        "top" to 0,
        "first" to 0,
        "one" to 0,
        "second" to 1,
        "two" to 1,
        "third" to 2,
        "three" to 2,
        "fourth" to 3,
        "four" to 3,
        "fifth" to 4,
        "five" to 4,
        "sixth" to 5,
        "six" to 5,
        "seventh" to 6,
        "seven" to 6,
        "eighth" to 7,
        "eight" to 7,
        "ninth" to 8,
        "nine" to 8,
        "tenth" to 9,
        "ten" to 9,
    )

    /** Said and written names of calculator keys, so "plus" finds a button labelled "+". */
    private val KEY_NAMES = listOf(
        "plus" to listOf("+", "add"),
        "minus" to listOf("-", "−", "–", "subtract"),
        "times" to listOf("×", "*", "x", "multiply", "multiplied by", "into"),
        "divide" to listOf("÷", "/", "divided by"),
        "equals" to listOf("=", "equal"),
        "percent" to listOf("%", "percentage"),
        "point" to listOf(".", "decimal point", "dot"),
        "clear" to listOf("c", "ac", "all clear"),
    ).flatMap { (key, names) -> names.map { it to key } + (key to key) }.toMap()
    private val OPERATORS = setOf("plus", "minus", "times", "divide", "percent")
    private val SUM_START = Regex("^(?:what is|what's|whats|calculate|work out|how much is)\\s+", RegexOption.IGNORE_CASE)
    private val SUM_PART = Regex("\\d|multiplied by|divided by|[a-z]+|[^\\sa-z\\d]")
    private val THOUSANDS = Regex("(?<=\\d),(?=\\d{3})")

    /**
     * The keys on screen to press for a spoken sum ("what is 12 plus 7", "45 x 6"), from clear to equals.
     * Null when it isn't a sum or a key is missing.
     */
    fun sumKeys(said: String, lines: List<OutlineLine>): List<OutlineLine>? {
        val sum = clean(said).replace(SUM_START, "").replace(THOUSANDS, "").lowercase(Locale.ROOT)
        val keys = SUM_PART.findAll(sum).toList().map { m ->
            when {
                m.value[0].isDigit() -> m.value
                m.value == "of" -> "times" // 15 percent of 200
                else -> KEY_NAMES[m.value] ?: return null
            }
        }.toMutableList()
        if (keys.firstOrNull()?.get(0)?.isDigit() != true || keys.none { it in OPERATORS }) return null
        if (keys.last() != "equals") keys += "equals"
        keys.add(0, "clear")
        val onScreen = lines.filter { it.tappable && !it.covered }.associateBy { normalize(it.name) }
        return keys.map { onScreen[it] ?: return null }
    }

    fun parse(said: String): ScreenCommand? {
        val clean = clean(said)
        if (clean.isEmpty()) return null

        // Type is literal: never apply the second-step rule to typed text.
        TYPE_RE.matchEntire(clean)?.let { return ScreenCommand.Type(it.groupValues[1]) }

        SCROLL_RE.matchEntire(clean)?.let { m ->
            val dir = m.groupValues[1].ifEmpty { m.groupValues[2] }
            return ScreenCommand.Scroll(!dir.equals("up", ignoreCase = true))
        }
        if (BACK_RE.matches(clean)) return ScreenCommand.Back
        if (HOME_RE.matches(clean)) return ScreenCommand.Home

        NTH_RE.matchEntire(clean)?.groupValues?.get(1)?.lowercase(Locale.ROOT)?.let { nth ->
            val index = if (nth == "last") -1 else ORDINALS.indexOf(nth).takeIf { it >= 0 } ?: nth.takeWhile(Char::isDigit).toIntOrNull()?.minus(1)
            if (index != null && index >= -1) return ScreenCommand.Nth(index)
        }
        TAP_RE.matchEntire(clean)?.let { m ->
            val label = m.groupValues[1].trim()
            if (label.isEmpty() || SECOND_STEP.containsMatchIn(label) || ORDINAL_START.containsMatchIn(label)) return null
            return ScreenCommand.Tap(label)
        }
        SEARCH_RE.matchEntire(clean)?.let { m ->
            if (clean.equals("search for", ignoreCase = true)) return null
            val query = m.groupValues[1].trim()
            if (query.isEmpty() || SECOND_STEP.containsMatchIn(query)) return null
            return ScreenCommand.Search(query)
        }
        OPEN_RE.matchEntire(clean)?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.isEmpty() || SECOND_STEP.containsMatchIn(name) || ORDINAL_START.containsMatchIn(name)) return null
            return ScreenCommand.Open(name)
        }
        return null
    }

    fun ordinal(said: String, count: Int): Int? {
        if (count <= 0) return null
        val norm = clean(said).lowercase(Locale.ROOT).replace(ORDINAL_PREFIX, "").trim()
        val idx = ORDINAL_DIGITS.matchEntire(norm)?.groupValues?.get(1)?.toIntOrNull()?.minus(1)
            ?: ORDINAL_WORDS.matchEntire(norm)?.groupValues?.get(1)?.let { word ->
                if (word == "bottom" || word == "last") count - 1 else WORD_INDEX[word]
            }
        return idx?.takeIf { it in 0 until count }
    }

    fun matches(label: String, lines: List<OutlineLine>): List<OutlineLine> {
        val target = normalize(label)
        if (target.isEmpty()) return emptyList()
        val candidates = lines.filter { it.tappable && !it.covered }
        val exact = candidates.filter { normalize(it.name) == target }
        if (exact.isNotEmpty()) return exact
        val needle = " $target "
        return candidates.filter {
            val n = normalize(it.name)
            n.isNotEmpty() && " $n ".contains(needle)
        }
    }

    /**
     * The big items of a list, top to bottom: named, tappable, at least [MIN_ROW_WIDTH] of the screen wide, and not
     * part of another one (a player inside its video card).
     */
    fun rows(lines: List<OutlineLine>, bounds: (Int) -> ScreenRect?): List<OutlineLine> {
        val all = lines.mapNotNull { line -> bounds(line.id)?.let { line to it } }
        val width = all.maxOfOrNull { it.second.right } ?: return emptyList()
        val wide = all.filter { (line, r) ->
            line.node.clickable && !line.node.editable && line.name.isNotEmpty() && r.bottom > r.top && r.right - r.left >= width * MIN_ROW_WIDTH
        }
        return wide.filter { (line, r) ->
            wide.none { (other, o) -> other !== line && o != r && o.left <= r.left && o.top <= r.top && o.right >= r.right && o.bottom >= r.bottom }
        }.distinctBy { it.second }.sortedBy { it.second.top }.map { it.first }
    }

    private const val MIN_ROW_WIDTH = 0.6

    internal fun exactMatches(label: String, lines: List<OutlineLine>): List<OutlineLine> {
        val target = normalize(label)
        if (target.isEmpty()) return emptyList()
        return lines.filter { it.tappable && !it.covered && normalize(it.name) == target }
    }

    private fun clean(said: String): String {
        var s = said.trim().replace(WS, " ")
        s = s.replace(TRAILING_PUNCT, "").trim()
        s = s.replace(LEADING_PLEASE, "").trim()
        s = s.replace(TRAILING_PLEASE, "").trim()
        return s.replace(TRAILING_PUNCT, "").trim()
    }

    private fun normalize(s: String): String {
        KEY_NAMES[s.trim().lowercase(Locale.ROOT)]?.let { return it }
        val sb = StringBuilder(s.length)
        var pendingSpace = false
        for (c in s) {
            if (c.isLetterOrDigit()) {
                if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                pendingSpace = false
                sb.append(c.lowercaseChar())
            } else {
                pendingSpace = true
            }
        }
        return sb.toString()
    }
}
