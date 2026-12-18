package com.prajanova.agent.ui.chat

import androidx.compose.runtime.Immutable

/** Block-level AST nodes produced by [Markdown.parse]. */
@Immutable
sealed interface MdBlock {
    @Immutable data class Paragraph(val spans: List<MdSpan>) : MdBlock
    @Immutable data class Heading(val level: Int, val spans: List<MdSpan>) : MdBlock
    @Immutable data class Bullet(val items: List<List<MdSpan>>) : MdBlock
    @Immutable data class Numbered(val start: Int, val items: List<List<MdSpan>>) : MdBlock
    @Immutable data class Code(val lang: String?, val text: String) : MdBlock
    @Immutable data class Quote(val spans: List<MdSpan>) : MdBlock
    @Immutable data class Table(val header: List<List<MdSpan>>, val rows: List<List<List<MdSpan>>>) : MdBlock
    data object Rule : MdBlock
}

/** Stable wrapper around parsed [MdBlock]s so Compose can skip unchanged markdown bodies. */
@Immutable
data class MdBlockList(val items: List<MdBlock> = emptyList())

/** Inline AST nodes inside blocks. */
@Immutable
sealed interface MdSpan {
    @Immutable data class Text(val s: String) : MdSpan
    @Immutable data class Bold(val children: List<MdSpan>) : MdSpan
    @Immutable data class Italic(val children: List<MdSpan>) : MdSpan
    @Immutable data class InlineCode(val s: String) : MdSpan
    @Immutable data class Link(val text: String, val url: String) : MdSpan
}

/** Pure-Kotlin linear-time Markdown parser (line-based block pass, then inline span pass). */
object Markdown {

    /** Converts markdown into plain speakable lines (one per block, list item, or table row). */
    fun speakable(text: String): String {
        if (text.isBlank()) return ""
        val blocks = parse(text)
        val out = ArrayList<String>()
        fun addLine(raw: String) {
            val clean = raw.replace(SPEAKABLE_WS, " ").trim()
            if (clean.isEmpty()) return
            val beforeClosers = clean.trimEnd('"', '\'', ')', ']', '”', '’')
            val hasEndPunct = beforeClosers.isNotEmpty() && beforeClosers.last() in ".!?।॥…。"
            out.add(if (hasEndPunct) clean else "$clean.")
        }
        for (block in blocks) {
            when (block) {
                is MdBlock.Paragraph -> addLine(spansPlainText(block.spans))
                is MdBlock.Heading -> addLine(spansPlainText(block.spans))
                is MdBlock.Quote -> addLine(spansPlainText(block.spans))
                is MdBlock.Bullet -> for (item in block.items) addLine(spansPlainText(item))
                is MdBlock.Numbered -> for (item in block.items) addLine(spansPlainText(item))
                is MdBlock.Table -> {
                    val headers = block.header.map { spansPlainText(it).replace(SPEAKABLE_WS, " ").trim() }
                    for (row in block.rows) {
                        val parts = ArrayList<String>()
                        for (col in row.indices) {
                            val cell = spansPlainText(row[col]).replace(SPEAKABLE_WS, " ").trim()
                            if (cell.isEmpty()) continue
                            if (col == 0) {
                                parts.add(cell)
                            } else {
                                val header = headers.getOrNull(col).orEmpty()
                                parts.add(if (header.isNotEmpty()) "$header: $cell" else cell)
                            }
                        }
                        if (parts.isNotEmpty()) addLine(parts.joinToString(", "))
                    }
                }
                is MdBlock.Code, MdBlock.Rule -> Unit
            }
        }
        return out.joinToString("\n")
    }

    private fun spansPlainText(spans: List<MdSpan>): String {
        val sb = StringBuilder()
        appendPlainSpans(spans, sb)
        return sb.toString()
    }

    private fun appendPlainSpans(spans: List<MdSpan>, out: StringBuilder) {
        for (span in spans) {
            when (span) {
                is MdSpan.Text -> out.append(span.s)
                is MdSpan.Bold -> appendPlainSpans(span.children, out)
                is MdSpan.Italic -> appendPlainSpans(span.children, out)
                is MdSpan.InlineCode -> out.append(span.s)
                is MdSpan.Link -> out.append(span.text)
            }
        }
    }

    private val SPEAKABLE_WS = Regex("""\s+""")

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
                val (items, nextIndex) = collectListItems(lines, i, ::parseBulletLine)
                blocks.add(MdBlock.Bullet(items.map(::parseInline)))
                i = nextIndex
                continue
            }

            val firstNum = parseNumberedLine(line)
            if (firstNum != null) {
                val (items, nextIndex) = collectListItems(lines, i, ::parseNumberedLine)
                blocks.add(MdBlock.Numbered(firstNum.first, items.map { parseInline(it.second) }))
                i = nextIndex
                continue
            }

            val table = parseTable(lines, i)
            if (table != null) {
                blocks.add(table.first)
                i = table.second
                continue
            }

            val paraLines = ArrayList<String>()
            while (i < lines.size && !lines[i].isBlank() && !startsSpecialBlock(lines, i)) {
                paraLines.add(lines[i])
                i++
            }
            blocks.add(MdBlock.Paragraph(parseInline(paraLines.joinToString("\n"))))
        }
        return blocks
    }

    private inline fun <T> collectListItems(
        lines: List<String>,
        startIndex: Int,
        parseLine: (String) -> T?,
    ): Pair<List<T>, Int> {
        val items = ArrayList<T>()
        var i = startIndex
        while (i < lines.size) {
            if (lines[i].isBlank()) {
                var next = i + 1
                while (next < lines.size && lines[next].isBlank()) next++
                if (next >= lines.size || isRule(lines[next]) || parseLine(lines[next]) == null) {
                    i = next
                    break
                }
                i = next
                continue
            }
            if (isRule(lines[i])) break
            val item = parseLine(lines[i]) ?: break
            items.add(item)
            i++
        }
        return items to i
    }

    private fun startsSpecialBlock(lines: List<String>, index: Int): Boolean =
        startsSpecialBlock(lines[index]) || parseTableHeader(lines, index) != null

    private fun startsSpecialBlock(line: String): Boolean =
        parseFenceOpen(line) != null ||
            isRule(line) ||
            parseHeading(line) != null ||
            parseQuoteLine(line) != null ||
            parseBulletLine(line) != null ||
            parseNumberedLine(line) != null

    private fun parseTable(lines: List<String>, startIndex: Int): Pair<MdBlock.Table, Int>? {
        val headerCells = parseTableHeader(lines, startIndex) ?: return null
        val colCount = headerCells.size
        val header = headerCells.map { parseInline(it) }
        val rows = ArrayList<List<List<MdSpan>>>()
        var i = startIndex + 2
        while (i < lines.size && !lines[i].isBlank()) {
            val rowCells = splitTableCells(lines[i]) ?: break
            rows.add(List(colCount) { col -> if (col < rowCells.size) parseInline(rowCells[col]) else emptyList() })
            i++
        }
        return MdBlock.Table(header = header, rows = rows) to i
    }

    private fun parseTableHeader(lines: List<String>, index: Int): List<String>? {
        if (index + 1 >= lines.size) return null
        val headerCells = splitTableCells(lines[index]) ?: return null
        val delimCells = splitTableCells(lines[index + 1]) ?: return null
        if (delimCells.size != headerCells.size || !delimCells.all(::isDelimiterCell)) return null
        return headerCells
    }

    private fun isDelimiterCell(cell: String): Boolean {
        if (cell.isEmpty()) return false
        var start = 0
        var end = cell.length
        if (cell[start] == ':') start++
        if (end > start && cell[end - 1] == ':') end--
        if (start >= end) return false
        for (k in start until end) {
            if (cell[k] != '-') return false
        }
        return true
    }

    private fun splitTableCells(line: String): List<String>? {
        val t = line.trim()
        if (t.isEmpty()) return null
        val parts = ArrayList<String>()
        val buf = StringBuilder()
        var hasPipe = false
        var i = 0
        while (i < t.length) {
            val ch = t[i]
            if (ch == '\\' && i + 1 < t.length) {
                if (t[i + 1] == '|') {
                    buf.append('|')
                } else {
                    buf.append(ch).append(t[i + 1])
                }
                i += 2
                continue
            }
            if (ch == '|') {
                hasPipe = true
                parts.add(buf.toString())
                buf.setLength(0)
                i++
                continue
            }
            buf.append(ch)
            i++
        }
        if (!hasPipe) return null
        parts.add(buf.toString())
        if (parts.isNotEmpty() && parts.first().isEmpty()) parts.removeAt(0)
        if (parts.isNotEmpty() && parts.last().isEmpty()) parts.removeAt(parts.lastIndex)
        if (parts.isEmpty()) return null
        for (idx in parts.indices) {
            parts[idx] = parts[idx].trim()
        }
        return parts
    }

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
        return s.substring(2).trimStart(' ', '\t')
    }

    private fun parseNumberedLine(line: String): Pair<Int, String>? {
        val s = line.trimStart(' ', '\t')
        var digitsEnd = 0
        while (digitsEnd < s.length && s[digitsEnd] in '0'..'9') digitsEnd++
        if (digitsEnd == 0 || digitsEnd + 1 >= s.length) return null
        if (s[digitsEnd] != '.' || (s[digitsEnd + 1] != ' ' && s[digitsEnd + 1] != '\t')) return null
        val num = s.substring(0, digitsEnd).toIntOrNull() ?: 1
        return num to s.substring(digitsEnd + 2).trimStart(' ', '\t')
    }

    private fun parseInline(s: String, start: Int = 0, end: Int = s.length): List<MdSpan> {
        if (start >= end) return emptyList()
        val out = ArrayList<MdSpan>()
        val textBuf = StringBuilder()

        var unclosedBackticks: UnclosedBackticks? = null
        var parenMatches: IntArray? = null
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
                val openLen = countRun(s, i, '`', end)
                val cache = unclosedBackticks ?: UnclosedBackticks().also { unclosedBackticks = it }
                val closeEnd = cache.findEnd(s, i, openLen, end)
                if (closeEnd != -1) {
                    val raw = s.substring(i + openLen, closeEnd - openLen)
                    val code = if (
                        raw.length >= 2 &&
                        raw.first() == ' ' &&
                        raw.last() == ' ' &&
                        raw.any { it != ' ' }
                    ) {
                        raw.substring(1, raw.length - 1)
                    } else {
                        raw
                    }
                    flushText()
                    out.add(MdSpan.InlineCode(code))
                    i = closeEnd
                    continue
                }
                repeat(openLen) { textBuf.append('`') }
                i += openLen
                continue
            }

            if (c == '[') {
                val link = tryParseLink(s, i, start, end) {
                    parenMatches ?: buildParenMatches(s, start, end).also { parenMatches = it }
                }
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

    private inline fun tryParseLink(
        s: String,
        linkStart: Int,
        inlineStart: Int,
        end: Int,
        getParenMatches: () -> IntArray,
    ): Pair<MdSpan.Link, Int>? {
        var j = linkStart + 1
        while (j < end) {
            val ch = s[j]
            if (ch == '\\' && j + 1 < end) {
                j += 2
                continue
            }
            if (ch == '[') return null
            if (ch == ']') {
                if (j + 1 >= end || s[j + 1] != '(') return null
                val closeParen = getParenMatches()[j + 1 - inlineStart]
                if (closeParen == -1) return null
                val label = s.substring(linkStart + 1, j)
                val url = s.substring(j + 2, closeParen).trim()
                return MdSpan.Link(label, url) to (closeParen + 1)
            }
            j++
        }
        return null
    }

    /** Precomputes matching ')' index for each '(' in [start, end), or -1 if unclosed. */
    private fun buildParenMatches(s: String, start: Int, end: Int): IntArray {
        val len = end - start
        val matches = IntArray(len) { -1 }
        val stack = IntArray(len)
        var top = 0
        var p = start
        while (p < end) {
            when (s[p]) {
                '\\' -> p += if (p + 1 < end) 2 else 1
                '(' -> {
                    stack[top++] = p
                    p++
                }
                ')' -> {
                    if (top > 0) matches[stack[--top] - start] = p
                    p++
                }
                else -> p++
            }
        }
        return matches
    }

    private fun countRun(s: String, start: Int, ch: Char, end: Int): Int {
        var k = start
        while (k < end && s[k] == ch) k++
        return k - start
    }

    private fun findCodeSpanEnd(s: String, openStart: Int, openLen: Int, end: Int): Int {
        var j = openStart + openLen
        while (j < end) {
            if (s[j] == '`') {
                val runLen = countRun(s, j, '`', end)
                if (runLen == openLen) return j + runLen
                j += runLen
            } else {
                j++
            }
        }
        return -1
    }

    private class UnclosedBackticks {
        private var noMoreSingle = false
        private var failedMulti: HashSet<Int>? = null

        fun findEnd(s: String, openStart: Int, openLen: Int, end: Int): Int {
            if (openLen == 1 && noMoreSingle) return -1
            if (openLen > 1 && failedMulti?.contains(openLen) == true) return -1
            val closeEnd = findCodeSpanEnd(s, openStart, openLen, end)
            if (closeEnd == -1) {
                if (openLen == 1) {
                    noMoreSingle = true
                } else {
                    (failedMulti ?: HashSet<Int>().also { failedMulti = it }).add(openLen)
                }
            }
            return closeEnd
        }
    }

    private fun findDoubleCloser(
        s: String,
        marker: Char,
        from: Int,
        end: Int,
        wordBoundary: Boolean = false,
    ): Int {
        var i = from
        var unclosedBackticks: UnclosedBackticks? = null
        while (i + 1 < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '`') {
                val openLen = countRun(s, i, '`', end)
                val cache = unclosedBackticks ?: UnclosedBackticks().also { unclosedBackticks = it }
                val closeEnd = cache.findEnd(s, i, openLen, end)
                i = if (closeEnd != -1) closeEnd else i + openLen
                continue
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
        var inDouble = false
        var unclosedBackticks: UnclosedBackticks? = null
        while (i < end) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < end) {
                i += 2
                continue
            }
            if (ch == '`') {
                val openLen = countRun(s, i, '`', end)
                val cache = unclosedBackticks ?: UnclosedBackticks().also { unclosedBackticks = it }
                val closeEnd = cache.findEnd(s, i, openLen, end)
                i = if (closeEnd != -1) closeEnd else i + openLen
                continue
            }
            if (ch == marker) {
                val runLen = countRun(s, i, marker, end)
                when {
                    runLen == 1 -> {
                        if (!wordBoundary || i + 1 >= end || !s[i + 1].isLetterOrDigit()) {
                            return i
                        }
                    }
                    runLen == 2 -> {
                        if (!wordBoundary || !inDouble || i + 2 >= end || !s[i + 2].isLetterOrDigit()) {
                            inDouble = !inDouble
                        }
                    }
                    runLen == 3 && inDouble -> {
                        val pos = i + 2
                        if (!wordBoundary || pos + 1 >= end || !s[pos + 1].isLetterOrDigit()) {
                            return pos
                        }
                    }
                }
                i += runLen
                continue
            }
            i++
        }
        return -1
    }

    private fun isEscapablePunctuation(ch: Char): Boolean =
        ch in "\\`*_{}[]()#+-.!"
}
