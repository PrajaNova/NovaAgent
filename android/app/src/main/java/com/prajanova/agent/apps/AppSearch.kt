package com.prajanova.agent.apps

import java.text.Normalizer

object AppSearch {
    const val EXACT = 0
    const val PREFIX = 1
    const val WORD_PREFIX = 2
    const val CONTAINS = 3
    const val SUBSEQUENCE = 4

    /** Lowercase, strip accents, non-alphanumerics to a single space, trimmed. */
    fun normalize(s: String): String {
        val d = Normalizer.normalize(s, Normalizer.Form.NFD)
        val sb = StringBuilder(d.length)
        var pendingSpace = false
        for (c in d) {
            when {
                Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> Unit
                c.isLetterOrDigit() -> {
                    if (pendingSpace && sb.isNotEmpty()) sb.append(' ')
                    pendingSpace = false
                    sb.append(c.lowercaseChar())
                }
                else -> pendingSpace = true
            }
        }
        return sb.toString()
    }

    fun filter(query: String, apps: List<AppEntry>): List<AppMatch> {
        val q = normalize(query)
        if (q.isEmpty()) return emptyList()
        val out = ArrayList<AppMatch>()
        for (app in apps) {
            val tier = tierOf(q, app.searchKey)
            if (tier >= 0) out.add(AppMatch(app, tier))
        }
        out.sortWith(COMPARATOR)
        return out
    }

    private val COMPARATOR = compareBy<AppMatch> { it.tier }
        .thenBy { it.app.isWork }
        .thenBy(String.CASE_INSENSITIVE_ORDER) { it.app.label }

    /** Returns the tier, or -1 for no match. [q] and [key] are already normalized. */
    private fun tierOf(q: String, key: String): Int {
        if (key == q) return EXACT
        if (key.startsWith(q)) return PREFIX
        var i = key.indexOf(q)
        if (i >= 0) {
            var contains = false
            while (i >= 0) {
                if (key[i - 1] == ' ') return WORD_PREFIX
                contains = true
                i = key.indexOf(q, i + 1)
            }
            if (contains) return CONTAINS
        }
        var qi = 0
        for (c in key) {
            if (c == q[qi] && ++qi == q.length) return SUBSEQUENCE
        }
        return -1
    }
}
