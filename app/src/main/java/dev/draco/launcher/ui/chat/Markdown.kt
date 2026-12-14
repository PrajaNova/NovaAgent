package dev.draco.launcher.ui.chat

/** Block-level AST nodes produced by [Markdown.parse]. */
sealed interface MdBlock {
    data class Paragraph(val spans: List<MdSpan>) : MdBlock
    data class Heading(val level: Int, val spans: List<MdSpan>) : MdBlock
    data class Bullet(val items: List<List<MdSpan>>) : MdBlock
    data class Numbered(val start: Int, val items: List<List<MdSpan>>) : MdBlock
    data class Code(val lang: String?, val text: String) : MdBlock
    data class Quote(val spans: List<MdSpan>) : MdBlock
    data object Rule : MdBlock
}

/** Inline AST nodes inside blocks. */
sealed interface MdSpan {
    data class Text(val s: String) : MdSpan
    data class Bold(val children: List<MdSpan>) : MdSpan
    data class Italic(val children: List<MdSpan>) : MdSpan
    data class InlineCode(val s: String) : MdSpan
    data class Link(val text: String, val url: String) : MdSpan
}

/** Pure-Kotlin linear-time Markdown parser (line-based block pass, then inline span pass). */
object Markdown {

    fun parse(text: String): List<MdBlock> {
        if (text.isEmpty()) return emptyList()
        val lines = text.split('\n').map { it.removeSuffix("\r") }
        val blocks = ArrayList<MdBlock>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.isBlank()) {
                i++
                continue
            }

            val fence = parseFenceOpen(line)
            if (fence != null) {
                val (fenceLen, lang) = fence
                val codeLines = ArrayList<String>()
                i++
                while (i < lines.size && !isFenceClose(lines[i], fenceLen)) {
                    codeLines.add(lines[i])
                    i++
                }
                if (i < lines.size) i++ // consume closing fence if present
                blocks.add(MdBlock.Code(lang = lang, text = codeLines.joinToString("\n")))
                continue
            }

            if (isRule(line)) {
                blocks.add(MdBlock.Rule)
                i++
                continue
            }

            val heading = parseHeading(line)
            if (heading != null) {
                blocks.add(MdBlock.Heading(heading.first, parseInline(heading.second)))
                i++
                continue
            }

            if (parseQuoteLine(line) != null) {
                val quoteLines = ArrayList<String>()
                while (i < lines.size) {
                    val q = parseQuoteLine(lines[i]) ?: break
                    quoteLines.add(q)
                    i++
                }
                blocks.add(MdBlock.Quote(parseInline(quoteLines.joinToString("\n"))))
                continue
            }

            if (parseBulletLine(line) != null) {
                val items = ArrayList<List<MdSpan>>()
                while (i < lines.size) {
                    val item = parseBulletLine(lines[i]) ?: break
                    items.add(parseInline(item))
                    i++
                }
                blocks.add(MdBlock.Bullet(items))
                continue
            }

            val firstNum = parseNumberedLine(line)
            if (firstNum != null) {
                val items = ArrayList<List<MdSpan>>()
                while (i < lines.size) {
                    val item = parseNumberedLine(lines[i]) ?: break
                    items.add(parseInline(item.second))
                    i++
                }
                blocks.add(MdBlock.Numbered(firstNum.first, items))
                continue
            }

            val paraLines = ArrayList<String>()
            while (i < lines.size && !lines[i].isBlank() && !startsSpecialBlock(lines[i])) {
                paraLines.add(lines[i])
                i++
            }
            blocks.add(MdBlock.Paragraph(parseInline(paraLines.joinToString("\n"))))
        }
        return blocks
    }

    private fun startsSpecialBlock(line: String): Boolean =
        parseFenceOpen(line) != null ||
            isRule(line) ||
            parseHeading(line) != null ||
            parseQuoteLine(line) != null ||
            parseBulletLine(line) != null ||
            parseNumberedLine(line) != null

    private fun trimLeadingSpaces(line: String, maxSpaces: Int): String {
        var idx = 0
        while (idx < line.length && idx < maxSpaces && line[idx] == ' ') idx++
        return if (idx == 0) line else line.substring(idx)
    }

    private fun parseFenceOpen(line: String): Pair<Int, String?>? {
        val s = trimLeadingSpaces(line, 3)
        if (!s.startsWith("```")) return null
        var count = 0
        while (count < s.length && s[count] == '`') count++
        val info = s.substring(count).trim()
        if (info.contains('`')) return null
        return count to info.ifEmpty { null }
    }

    private fun isFenceClose(line: String, openLen: Int): Boolean {
        val s = trimLeadingSpaces(line, 3)
        var count = 0
        while (count < s.length && s[count] == '`') count++
        if (count < openLen) return false
        for (k in count until s.length) {
            if (!s[k].isWhitespace()) return false
        }
        return true
    }

    private fun isRule(line: String): Boolean {
        val t = line.trim()
        if (t.length < 3) return false
        val marker = t[0]
        if (marker != '-' && marker != '*' && marker != '_') return false
        var count = 0
        for (ch in t) {
            when (ch) {
                marker -> count++
                ' ', '\t' -> Unit
                else -> return false
            }
        }
        return count >= 3
    }

    private fun parseHeading(line: String): Pair<Int, String>? {
        val s = trimLeadingSpaces(line, 3)
        var level = 0
        while (level < s.length && level < 7 && s[level] == '#') level++
        if (level !in 1..6) return null
        if (level < s.length && s[level] != ' ' && s[level] != '\t') return null
        val content = if (level < s.length) s.substring(level + 1).trim() else ""
        return level to content
    }

    private fun parseQuoteLine(line: String): String? {
        val s = trimLeadingSpaces(line, 3)
        if (!s.startsWith('>')) return null
        val after = if (s.length > 1 && (s[1] == ' ' || s[1] == '\t')) 2 else 1
        return s.substring(after)
    }

    private fun parseBulletLine(line: String): String? {
        val s = line.trimStart(' ', '\t')
        if (s.length < 2) return null
        val marker = s[0]
        if (marker != '-' && marker != '*' && marker != '+') return null
        if (s[1] != ' ' && s[1] != '\t') return null
        return s.substring(2)
    }

    private fun parseNumberedLine(line: String): Pair<Int, String>? {
        val s = line.trimStart(' ', '\t')
        var digitsEnd = 0
        while (digitsEnd < s.length && s[digitsEnd] in '0'..'9') digitsEnd++
        if (digitsEnd == 0 || digitsEnd + 1 >= s.length) return null
        if (s[digitsEnd] != '.' || (s[digitsEnd + 1] != ' ' && s[digitsEnd + 1] != '\t')) return null
        val num = s.substring(0, digitsEnd).toIntOrNull() ?: 1
        return num to s.substring(digitsEnd + 2)
    }

    private fun parseInline(s: String, start: Int = 0, end: Int = s.length): List<MdSpan> {
        if (start >= end) return emptyList()
        val out = ArrayList<MdSpan>()
        val textBuf = StringBuilder()

        var noMoreBacktick = false
        var noMoreDoubleStar = false
        var noMoreDoubleUnder = false
        var noMoreSingleStar = false
        var noMoreSingleUnder = false

        fun flushText() {
            if (textBuf.isNotEmpty()) {
                out.add(MdSpan.Text(textBuf.toString()))
                textBuf.setLength(0)
            }
        }

        var i = start
        while (i < end) {
            val c = s[i]

            if (c == '\\' && i + 1 < end && isEscapablePunctuation(s[i + 1])) {
                textBuf.append(s[i + 1])
                i += 2
                continue
            }

            if (c == '`') {
                if (!noMoreBacktick) {
                    val close = findChar(s, '`', i + 1, end)
                    if (close == -1) {
                        noMoreBacktick = true
                    } else if (close > i + 1) {
                        flushText()
                        out.add(MdSpan.InlineCode(s.substring(i + 1, close)))
                        i = close + 1
                        continue
                    }
                }
                textBuf.append('`')
                i++
                continue
            }

            if (c == '[') {
                val link = tryParseLink(s, i, end)
                if (link != null) {
                    flushText()
                    out.add(link.first)
                    i = link.second
                    continue
                }
                textBuf.append('[')
                i++
                continue
            }

            if (c == '*' && i + 1 < end && s[i + 1] == '*') {
                if (!noMoreDoubleStar) {
                    val close = findDoubleCloser(s, '*', i + 2, end)
                    if (close == -1) {
                        noMoreDoubleStar = true
                    } else if (close > i + 2) {
                        flushText()
                        out.add(MdSpan.Bold(parseInline(s, i + 2, close)))
                        i = close + 2
                        continue
                    }
                }
                textBuf.append("**")
                i += 2
                continue
            }

            if (c == '_' && i + 1 < end && s[i + 1] == '_') {
                val canOpen = i == start || !s[i - 1].isLetterOrDigit()
                if (canOpen && !noMoreDoubleUnder) {
                    val close = findDoubleCloser(s, '_', i + 2, end, wordBoundary = true)
                    if (close == -1) {
                        noMoreDoubleUnder = true
                    } else if (close > i + 2) {
                        flushText()
                        out.add(MdSpan.Bold(parseInline(s, i + 2, close)))
                        i = close + 2
                        continue
                    }
                }
                textBuf.append("__")
                i += 2
                continue
            }

            if (c == '*') {
                if (!noMoreSingleStar) {
                    val close = findSingleCloser(s, '*', i + 1, end, wordBoundary = false)
                    if (close == -1) {
                        noMoreSingleStar = true
                    } else if (close > i + 1) {
                        flushText()
                        out.add(MdSpan.Italic(parseInline(s, i + 1, close)))
                        i = close + 1
                        continue
                    }
                }
                textBuf.append('*')
                i++
                continue
            }

            if (c == '_') {
                val canOpen = i == start || !s[i - 1].isLetterOrDigit()
                if (canOpen && !noMoreSingleUnder) {
                    val close = findSingleCloser(s, '_', i + 1, end, wordBoundary = true)
                    if (close == -1) {
                        noMoreSingleUnder = true
                    } else if (close > i + 1) {
                        flushText()
                        out.add(MdSpan.Italic(parseInline(s, i + 1, close)))
                        i = close + 1
                        continue
                    }
                }
                textBuf.append('_')
                i++
                continue
            }

            textBuf.append(c)
            i++
        }

        flushText()
        return out
    }

    private fun tryParseLink(s: String, start: Int, end: Int): Pair<MdSpan.Link, Int>? {
        var j = start + 1
        while (j < end) {
            val ch = s[j]
            if (ch == '\\' && j + 1 < end) {
                j += 2
                continue
            }
            if (ch == '[') return null
            if (ch == ']') {
                if (j + 1 >= end || s[j + 1] != '(') return null
                var k = j + 2
                var depth = 1
                while (k < end && depth > 0) {
                    val u = s[k]
                    if (u == '\\' && k + 1 < end) {
                        k += 2
                        continue
                    }
                    when (u) {
                        '(' -> depth++
                        ')' -> depth--
                    }
                    k++
                }
                if (depth != 0) return null
                val label = s.substring(start + 1, j)
                val url = s.substring(j + 2, k - 1).trim()
                return MdSpan.Link(label, url) to k
            }
            j++
        }
        return null
    }

    private fun findChar(s: String, target: Char, from: Int, end: Int): Int {
        for (i in from until end) {
            if (s[i] == target) return i
        }
        return -1
    }

    private fun findDoubleCloser(
        s: String,
        marker: Char,
        from: Int,
        end: Int,
        wordBoundary: Boolean = false,
    ): Int {
        var i = from
        while (i + 1 < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '`') {
                val close = findChar(s, '`', i + 1, end)
                if (close != -1) {
                    i = close + 1
                    continue
                }
            }
            if (ch == marker && s[i + 1] == marker) {
                // Align to end of a 3-char run (e.g. ***bold*** -> inner *bold*).
                var pos = i
                if (pos + 2 < end && s[pos + 2] == marker && (pos + 3 >= end || s[pos + 3] != marker)) {
                    pos++
                }
                if (!wordBoundary || pos + 2 >= end || !s[pos + 2].isLetterOrDigit()) {
                    return pos
                }
            }
            i++
        }
        return -1
    }

    private fun findSingleCloser(
        s: String,
        marker: Char,
        from: Int,
        end: Int,
        wordBoundary: Boolean,
    ): Int {
        var i = from
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '`') {
                val close = findChar(s, '`', i + 1, end)
                if (close != -1) {
                    i = close + 1
                    continue
                }
            }
            if (ch == marker) {
                if (i + 1 < end && s[i + 1] == marker) {
                    i += 2
                    continue
                }
                if (!wordBoundary || i + 1 >= end || !s[i + 1].isLetterOrDigit()) {
                    return i
                }
            }
            i++
        }
        return -1
    }

    private fun isEscapablePunctuation(ch: Char): Boolean =
        ch in "\\`*_{}[]()#+-.!"
}
