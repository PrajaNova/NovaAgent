package dev.draco.launcher.brain

/**
 * Hides Qwen3 `<think>…</think>` blocks from a streamed reply, with state across chunk boundaries.
 * Text that could be the start of a tag is held back until the next chunk decides it; whitespace right
 * after a closing tag is trimmed. [feed] returns the visible text for a chunk (often empty); [flush]
 * returns what was held back at the end (an unclosed think block shows nothing).
 */
class ThinkFilter {
    private val buf = StringBuilder()
    private var inThink = false
    private var trimLeading = false

    fun feed(chunk: String): String {
        buf.append(chunk)
        val out = StringBuilder()
        while (true) {
            if (inThink) {
                val end = buf.indexOf(CLOSE)
                if (end < 0) {
                    // Keep only what could be the start of the closing tag.
                    val keep = partialSuffix(CLOSE)
                    buf.delete(0, buf.length - keep)
                    break
                }
                buf.delete(0, end + CLOSE.length)
                inThink = false
                trimLeading = true
            } else {
                val start = buf.indexOf(OPEN)
                if (start >= 0) {
                    visible(out, buf.substring(0, start))
                    buf.delete(0, start + OPEN.length)
                    inThink = true
                } else {
                    val keep = partialSuffix(OPEN)
                    visible(out, buf.substring(0, buf.length - keep))
                    buf.delete(0, buf.length - keep)
                    break
                }
            }
        }
        return out.toString()
    }

    fun flush(): String {
        val out = StringBuilder()
        if (!inThink) visible(out, buf.toString())
        buf.setLength(0)
        return out.toString()
    }

    private fun visible(out: StringBuilder, text: String) {
        var t = text
        if (trimLeading) {
            t = t.trimStart()
            if (t.isNotEmpty()) trimLeading = false
        }
        out.append(t)
    }

    /** Length of the longest suffix of [buf] that is a proper prefix of [tag]. */
    private fun partialSuffix(tag: String): Int {
        for (n in minOf(tag.length - 1, buf.length) downTo 1) {
            if (buf.regionMatches(buf.length - n, tag, 0, n)) return n
        }
        return 0
    }

    private fun StringBuilder.regionMatches(start: Int, other: String, otherStart: Int, len: Int): Boolean {
        for (i in 0 until len) if (this[start + i] != other[otherStart + i]) return false
        return true
    }

    private companion object {
        const val OPEN = "<think>"
        const val CLOSE = "</think>"
    }
}
