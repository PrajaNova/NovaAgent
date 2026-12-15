package dev.draco.launcher.brain

/**
 * Hides Qwen3 `<think>…</think>` blocks from a streamed reply, with state across chunk boundaries.
 * - Text that could be the start of a tag is held back until the next chunk decides it.
 * - Whitespace right after a closing tag is trimmed; a stray `</think>` outside a block is dropped.
 * - An unclosed block is held, not lost: [flush] releases its text (the model never closed the tag, so
 *   that text is the answer).
 * [feed] returns the visible text for a chunk (often empty); [flush] returns what was held at the end.
 */
class ThinkFilter {
    private val buf = StringBuilder()
    private val thinking = StringBuilder()
    private var inThink = false
    private var trimLeading = false

    fun feed(chunk: String): String {
        buf.append(chunk)
        val out = StringBuilder()
        while (true) {
            if (inThink) {
                val end = buf.indexOf(CLOSE)
                if (end < 0) {
                    // Keep only what could be the start of the closing tag; the rest is held for flush.
                    val keep = partialSuffix(CLOSE)
                    thinking.append(buf, 0, buf.length - keep)
                    buf.delete(0, buf.length - keep)
                    break
                }
                buf.delete(0, end + CLOSE.length)
                thinking.setLength(0)
                inThink = false
                trimLeading = true
            } else {
                val open = buf.indexOf(OPEN)
                val stray = buf.indexOf(CLOSE)
                when {
                    stray >= 0 && (open < 0 || stray < open) -> {
                        visible(out, buf.substring(0, stray))
                        buf.delete(0, stray + CLOSE.length)
                    }
                    open >= 0 -> {
                        visible(out, buf.substring(0, open))
                        buf.delete(0, open + OPEN.length)
                        inThink = true
                    }
                    else -> {
                        val keep = maxOf(partialSuffix(OPEN), partialSuffix(CLOSE))
                        visible(out, buf.substring(0, buf.length - keep))
                        buf.delete(0, buf.length - keep)
                        break
                    }
                }
            }
        }
        return out.toString()
    }

    fun flush(): String {
        val out = StringBuilder()
        if (inThink) {
            trimLeading = true
            visible(out, thinking.toString() + buf)
            inThink = false
        } else {
            visible(out, buf.toString())
        }
        thinking.setLength(0)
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
            if ((0 until n).all { buf[buf.length - n + it] == tag[it] }) return n
        }
        return 0
    }

    private companion object {
        const val OPEN = "<think>"
        const val CLOSE = "</think>"
    }
}
