package com.prajanova.agent.voice.tts


/** Turns markdown replies into short speakable sentences. Code, tables and extra list items are never spoken. */
object SpeechText {
    private val LIST_ITEM = Regex("""^\s*(?:[-*+]|\d+[.)])\s+""")
    private val LINK = Regex("""!?\[([^\]]*)]\((?:[^()]|\([^()]*\))*\)""")
    private val HEADING = Regex("""^\s{0,3}#{1,6}\s+""")
    private val QUOTE = Regex("""^\s*(?:>\s?)+""")
    private val URL = Regex("""https?://\S*[^\s.,;:!?)\]>"'”’]""")
    private val ITALIC = Regex("""(?<![\w*])\*(?=\S)|(?<=\S)\*(?![\w*])""")
    private val SPACE_BEFORE_PUNCT = Regex("""\s+([.,!?;:])""")
    private val INITIALS = Regex("""^(?:\p{L}\.)*\p{L}$""")
    private const val TERMINATORS = "।॥.!?…。"
    private const val CLOSERS = "\"')]”’"
    private val ABBREVIATIONS = setOf(
        "dr", "mr", "mrs", "ms", "st", "vs", "approx", "no", "etc", "e.g", "i.e", "u.s", "prof", "jr", "sr",
    )

    data class Opening(val sentences: List<String>, val cut: Boolean)

    private class Parsed(val sentences: List<String>, val inFence: Boolean)

    /** Speakable sentences in order, terminators kept, markdown stripped. */
    fun sentences(markdown: String): List<String> = parse(markdown).sentences

    /**
     * Opening prose before the first list item, table row, code fence or heading, capped at [maxSentences].
     * [Opening.cut] is true when anything was left unspoken. Non-final buffers hold back the last sentence
     * unless a structured block has already started.
     */
    fun opening(buffer: String, final: Boolean, maxSentences: Int): Opening {
        val logical = ArrayList<String>()
        var stoppedAtStructure = false
        for (raw in buffer.lines()) {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (
                trimmed.startsWith("```") ||
                trimmed.startsWith("~~~") ||
                trimmed.startsWith("|") ||
                LIST_ITEM.containsMatchIn(raw) ||
                HEADING.containsMatchIn(raw)
            ) {
                stoppedAtStructure = true
                break
            }
            logical.add(raw)
        }
        val all = ArrayList<String>()
        for (line in logical) splitLine(clean(line), all)
        val ready = if (final || stoppedAtStructure || all.isEmpty()) {
            all
        } else {
            val last = all.last()
            val ended = buffer.last() == '\n' || when (last.trimEnd(*CLOSERS.toCharArray()).lastOrNull()) {
                '!', '?', '।', '॥', '。' -> true
                else -> false
            }
            if (ended) all else all.dropLast(1)
        }
        val capped = if (maxSentences <= 0) emptyList() else ready.take(maxSentences)
        val cut = stoppedAtStructure || all.size > maxSentences
        return Opening(capped, cut)
    }

    private fun parse(markdown: String): Parsed {
        val logical = ArrayList<String>()
        var inFence = false
        var listItems = 0
        var itemKept = false
        var inItem = false
        for (raw in markdown.lines()) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
                inItem = false
                continue
            }
            if (inFence) continue
            if (trimmed.startsWith("|")) { inItem = false; continue }
            if (trimmed.isEmpty()) { inItem = false; continue }
            if (LIST_ITEM.containsMatchIn(raw)) {
                inItem = true
                itemKept = ++listItems == 1
                if (itemKept) logical.add(raw.replace(LIST_ITEM, ""))
                continue
            }
            if (inItem && raw.first().isWhitespace()) {
                // wrapped continuation of the previous list item
                if (itemKept && logical.isNotEmpty()) logical[logical.lastIndex] = logical.last() + " " + trimmed
                continue
            }
            inItem = false
            listItems = 0
            logical.add(raw)
        }
        val out = ArrayList<String>()
        for (line in logical) splitLine(clean(line), out)
        return Parsed(out, inFence)
    }

    private fun clean(raw: String): String {
        var s = raw.replace(QUOTE, "").replace(HEADING, "")
            .replace(LINK, "$1")
            .replace(URL, "link")
            .replace("**", "").replace("__", "").replace("`", "")
            .replace(ITALIC, "")
        val sb = StringBuilder()
        s.codePoints().forEach { cp -> if (!isEmoji(cp)) sb.appendCodePoint(cp) }
        val stripped = sb.toString()
        return if (stripped.length != s.length) stripped.replace(SPACE_BEFORE_PUNCT, "$1") else s
    }

    private fun isEmoji(cp: Int): Boolean =
        cp in 0x1F000..0x1FAFF || cp in 0x2600..0x27BF || cp in 0x2B00..0x2BFF ||
            cp == 0xFE0F || cp == 0x200D || cp == 0x20E3

    private fun splitLine(line: String, out: MutableList<String>) {
        val sb = StringBuilder()
        var i = 0
        fun flush() {
            val s = sb.toString().trim()
            sb.setLength(0)
            if (s.any { it.isLetterOrDigit() }) out.add(s)
        }
        while (i < line.length) {
            val c = line[i]
            sb.append(c)
            i++
            if (c !in TERMINATORS) continue
            val tokenBefore = if (c == '.') tokenBefore(sb) else ""
            while (i < line.length && (line[i] in TERMINATORS || line[i] in CLOSERS)) sb.append(line[i++])
            val atEnd = i >= line.length || line[i].isWhitespace()
            when {
                c == '।' || c == '॥' || c == '。' -> flush()
                !atEnd -> {}
                c == '.' || c == '…' -> {
                    val next = line.substring(i).firstOrNull { !it.isWhitespace() }
                    val abbreviation = c == '.' && (tokenBefore in ABBREVIATIONS || INITIALS.matches(tokenBefore))
                    val continues = c == '.' && next != null && (next.isLowerCase() || next.isDigit())
                    if (!abbreviation && !continues) flush()
                }
                else -> flush()
            }
        }
        flush()
    }

    /** The word (letters and dots) directly before the final '.' in [sb], lowercased. */
    private fun tokenBefore(sb: StringBuilder): String {
        var j = sb.length - 2
        while (j >= 0 && (sb[j].isLetter() || sb[j] == '.')) j--
        return sb.substring(j + 1, sb.length - 1).lowercase()
    }

    /**
     * Sentences of a streamed [buffer] that will not change as more text arrives. The last sentence is held
     * back until it clearly ended (a period needs a newline or the next sentence to rule out abbreviations);
     * with [final] true everything is complete.
     */
    fun completed(buffer: String, final: Boolean): List<String> {
        val parsed = parse(buffer)
        val all = parsed.sentences
        if (final || all.isEmpty() || parsed.inFence) return all
        val last = all.last()
        val ended = buffer.last() == '\n' || when (last.trimEnd(*CLOSERS.toCharArray()).lastOrNull()) {
            '!', '?', '।', '॥', '。' -> true
            else -> false
        }
        return if (ended) all else all.dropLast(1)
    }

    /**
     * Splits a long opening sentence (> [maxChars]) into two halves so TTS can start speaking the first half
     * sooner. Prefers a comma, semicolon, colon or dash break; falls back to a word boundary.
     */
    fun splitFirst(sentence: String, maxChars: Int = 60): List<String> {
        val trimmed = sentence.trim()
        if (trimmed.length <= maxChars || maxChars < 20) return listOf(trimmed)
        val minHead = (maxChars / 4).coerceAtLeast(12)
        val minTail = 10
        val upper = minOf(maxChars, trimmed.length - minTail)
        if (upper <= minHead) return listOf(trimmed)

        var punctBreak = -1
        for (i in upper downTo minHead) {
            val c = trimmed[i]
            if (c == ',' || c == ';' || c == ':' || c == '—' || c == '–') {
                val after = i + 1
                if (after >= trimmed.length || trimmed[after].isWhitespace()) {
                    punctBreak = after
                    break
                }
            }
        }
        val cut = if (punctBreak > 0) {
            punctBreak
        } else {
            var spaceBreak = -1
            val spaceMin = (maxChars / 2).coerceAtLeast(minHead)
            for (i in upper downTo spaceMin) {
                if (trimmed[i].isWhitespace()) {
                    spaceBreak = i
                    break
                }
            }
            spaceBreak
        }
        if (cut <= 0) return listOf(trimmed)
        val first = trimmed.substring(0, cut).trim()
        val second = trimmed.substring(cut).trim()
        if (first.isEmpty() || second.isEmpty()) return listOf(trimmed)
        return listOf(first, second)
    }

    /** True if more than half of the letters in [sentence] are Devanagari (U+0900..U+097F). */
    fun isHindi(sentence: String): Boolean {
        var dev = 0
        var other = 0
        for (c in sentence) {
            val type = Character.getType(c)
            val isMark = type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt()
            if (c.code in 0x0900..0x097F) {
                if (c.isLetter() || isMark) dev++
            } else if (c.isLetter()) other++
        }
        val total = dev + other
        return total > 0 && dev * 2 >= total
    }
}
