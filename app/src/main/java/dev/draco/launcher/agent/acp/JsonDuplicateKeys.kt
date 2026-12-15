package dev.draco.launcher.agent.acp

/**
 * Finds duplicate member names in raw JSON text. kotlinx keeps only the last of a repeated key, so a
 * permission request whose JSON repeats a key may show the policy a different value than the tool runs.
 */
internal object JsonDuplicateKeys {
    /** True when any object repeats a key (compared after unescaping), or [text] is not well-formed enough to tell. */
    fun hasDuplicateKeys(text: String): Boolean {
        // One entry per open container: the keys seen so far for an object, null for an array. No recursion.
        val open = ArrayList<HashSet<String>?>()
        var expectKey = false
        var i = 0
        val n = text.length
        while (i < n) {
            when (text[i]) {
                '{' -> { open.add(HashSet()); expectKey = true; i++ }
                '[' -> { open.add(null); expectKey = false; i++ }
                '}', ']' -> {
                    if (open.isEmpty()) return true
                    open.removeAt(open.lastIndex)
                    expectKey = false
                    i++
                }
                ',' -> { expectKey = open.isNotEmpty() && open[open.lastIndex] != null; i++ }
                ':' -> { expectKey = false; i++ }
                '"' -> {
                    val sb = StringBuilder()
                    i++
                    while (true) {
                        if (i >= n) return true
                        val c = text[i]
                        if (c == '"') { i++; break }
                        if (c == '\\') {
                            if (i + 1 >= n) return true
                            val e = text[i + 1]
                            if (e == 'u') {
                                if (i + 6 > n) return true
                                val code = text.substring(i + 2, i + 6).toIntOrNull(16) ?: return true
                                sb.append(code.toChar())
                                i += 6
                            } else {
                                sb.append(
                                    when (e) {
                                        'n' -> '\n'
                                        't' -> '\t'
                                        'r' -> '\r'
                                        'b' -> '\b'
                                        'f' -> '\u000C'
                                        else -> e
                                    },
                                )
                                i += 2
                            }
                        } else {
                            sb.append(c)
                            i++
                        }
                    }
                    if (expectKey) {
                        val keys = open.lastOrNull() ?: return true
                        if (!keys.add(sb.toString())) return true
                        expectKey = false
                    }
                }
                else -> i++
            }
        }
        return open.isNotEmpty()
    }
}
