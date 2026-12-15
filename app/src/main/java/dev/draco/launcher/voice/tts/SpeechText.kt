package dev.draco.launcher.voice.tts

/** Turns markdown replies into short speakable sentences. Code, tables and extra list items are never spoken. */
object SpeechText {
    private val LIST_ITEM = Regex("""^\s*(?:[-*+]|\d+[.)])\s+""")
    private val LINK = Regex("""!?\[([^\]]*)]\([^)]*\)""")
    private val HEADING = Regex("""^\s{0,3}#{1,6}\s+""")
    private val TERMINATORS = "।.!?"
    private val CLOSERS = "\"')]”’"

    /** Speakable sentences in order, terminators kept, markdown stripped. */
    fun sentences(markdown: String): List<String> {
        val out = ArrayList<String>()
        var inFence = false
        var listItems = 0
        for (raw in markdown.lines()) {
            val trimmed = raw.trim()
            if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                inFence = !inFence
                continue
            }
            if (inFence) continue
            if (trimmed.startsWith("|")) continue
            var line = raw
            if (LIST_ITEM.containsMatchIn(line)) {
                if (++listItems > 1) continue
                line = line.replace(LIST_ITEM, "")
            } else if (trimmed.isNotEmpty()) {
                listItems = 0
            }
            line = line.replace(HEADING, "")
                .replace(LINK, "$1")
                .replace("**", "").replace("__", "").replace("`", "")
                .replace(Regex("""(?<![\w*])\*(?=\S)|(?<=\S)\*(?![\w*])"""), "")
            splitLine(line, out)
        }
        return out
    }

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
            if (c in TERMINATORS) {
                // swallow a run of terminators and closing quotes: "?!", ".)"
                while (i < line.length && (line[i] in TERMINATORS || line[i] in CLOSERS)) sb.append(line[i++])
                val atEnd = i >= line.length || line[i].isWhitespace()
                if (c == '।' || atEnd) flush()
            }
        }
        flush()
    }

    /**
     * Sentences of a streamed [buffer] that will not change as more text arrives. The last sentence is held
     * back until it clearly ended; with [final] true everything is complete.
     */
    fun completed(buffer: String, final: Boolean): List<String> {
        val all = sentences(buffer)
        if (final || all.isEmpty()) return all
        val last = all.last()
        val ended = buffer.last() == '\n' || when (last.trimEnd(*CLOSERS.toCharArray()).lastOrNull()) {
            '!', '?', '।' -> true
            '.' -> buffer.last().isWhitespace()
            else -> false
        }
        return if (ended) all else all.dropLast(1)
    }

    /** True if [sentence] contains Devanagari (U+0900..U+097F). */
    fun isDevanagari(sentence: String): Boolean = sentence.any { it.code in 0x0900..0x097F }
}
