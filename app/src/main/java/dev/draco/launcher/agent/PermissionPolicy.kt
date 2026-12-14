package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpProtocol
import dev.draco.launcher.agent.acp.PermissionOption
import dev.draco.launcher.agent.acp.str
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Decision produced by [PermissionPolicy] for an incoming ACP tool permission request. */
sealed interface PolicyDecision {
    data class AutoAllow(val optionId: String) : PolicyDecision

    /** Null [allowAlwaysKey] hides the "Always allow" action. */
    data class Ask(val allowAlwaysKey: String?) : PolicyDecision

    data object AlwaysAsk : PolicyDecision
}

/**
 * Evaluates ACP permission requests against §13B.2 safety rules.
 *
 * Shell commands never receive a blanket "Always allow": risky commands always ask, and
 * non-risky simple commands can only be remembered per exact program (`prog:<program>`).
 */
object PermissionPolicy {
    private const val MAX_NESTED_DEPTH = 16

    private val RISKY_WORDS = setOf(
        "rm",
        "rish",
        "am",
        "pm",
        "settings",
        "svc",
        "cmd",
        "dd",
        "mkfs",
        "reboot",
        "shutdown",
        "termux-sms-send",
        "termux-telephony-call",
    )

    private val READ_ONLY_KINDS = setOf("read", "search", "think", "fetch")
    private val READ_ONLY_TOOLS = setOf("find_files", "read_file_text")
    private val SHELL_WRAPPER_TOOLS = setOf("phone_shell", "run_command", "call_mcp_tool")

    private val SHELL_EXECUTORS = setOf(
        "sh", "bash", "dash", "ash", "zsh", "ksh", "mksh", "csh", "tcsh", "fish",
        "su", "rish", "busybox",
    )

    private val NON_AUTO_ALLOWABLE_PROGRAMS = SHELL_EXECUTORS + setOf(
        "sudo", "doas", "eval", "exec", "env", "command", "builtin",
        "xargs", "nohup", "timeout", "nice", "watch",
        "python", "python2", "python3", "perl", "ruby", "node", "nodejs", "php", "lua",
        "awk", "gawk", "mawk", "nawk", "sed",
    )

    private val DANGEROUS_ENV_NAMES = setOf(
        "PATH", "BASH_ENV", "ENV", "IFS", "CDPATH",
        "PYTHONPATH", "PYTHONHOME", "PERL5OPT", "PERL5LIB", "RUBYOPT", "RUBYLIB",
        "PROMPT_COMMAND", "FPATH", "ZDOTDIR",
    )

    private val SUDO_ARG_FLAGS = setOf("-u", "-g", "-C", "-p", "-h", "-r", "-t", "-U", "-T")
    private val ENV_ASSIGN_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*")
    private val SHORT_C_FLAG_RE = Regex("^-[A-Za-z]*c[A-Za-z]*$")
    private val SCRIPT_INTERPRETERS = setOf(
        "python", "python2", "python3", "perl", "ruby", "node", "nodejs", "php", "lua",
    )
    private val WORD_BOUNDARY_RISKY_RE = Regex(
        "(?:^|[^A-Za-z0-9_-])(" +
            RISKY_WORDS.joinToString("|") { Regex.escape(it) } +
            "|mkfs\\.[A-Za-z0-9_+-]+)(?=$|[^A-Za-z0-9_-])",
    )

    fun decide(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision {
        val shellCmd = shellCommandOf(req)
        if (shellCmd != null) {
            val lex = lexShell(shellCmd)
            if (containsRiskyCommand(lex, depth = 0)) {
                return PolicyDecision.AlwaysAsk
            }
            val prog = analyzeProgram(lex)
            if (prog == null ||
                lex.hasComplexSyntax ||
                lex.hasUnclosedQuote ||
                prog.usedSudo ||
                prog.usedDangerousEnv ||
                prog.hadSlash ||
                prog.name in NON_AUTO_ALLOWABLE_PROGRAMS
            ) {
                return PolicyDecision.Ask(null)
            }
            val key = "prog:${prog.name}"
            if (key in allowList) {
                val optionId = allowOnceOptionId(req.options)
                if (optionId != null) return PolicyDecision.AutoAllow(optionId)
            }
            return PolicyDecision.Ask(key)
        }

        val toolName = toolNameOf(req)
        val isShellTool = toolName in SHELL_WRAPPER_TOOLS
        val isReadOnly = !isShellTool && (
            req.toolCall.kind in READ_ONLY_KINDS ||
                (req.toolCall.kind == "other" && toolName in READ_ONLY_TOOLS)
            )
        if (isReadOnly && toolName != null) {
            val key = "tool:$toolName"
            if (key in allowList) {
                val optionId = allowOnceOptionId(req.options)
                if (optionId != null) return PolicyDecision.AutoAllow(optionId)
            }
            return PolicyDecision.Ask(key)
        }
        return PolicyDecision.Ask(null)
    }

    /**
     * Extracts the shell command string from ACP `rawInput` or agy's `phone_shell` / `run_command` shapes.
     */
    fun shellCommandOf(req: AcpEvent.PermissionRequest): String? {
        val raw = req.toolCall.rawInput as? JsonObject ?: return null
        if (req.toolCall.title == "call_mcp_tool") {
            val toolName = raw.str("ToolName") ?: raw.str("toolName")
            if (toolName != "phone_shell") return null
            val argsObj = when (val argsElem = raw["Arguments"] ?: raw["arguments"]) {
                is JsonObject -> argsElem
                is JsonPrimitive if argsElem.isString -> runCatching {
                    AcpProtocol.json.parseToJsonElement(argsElem.content) as? JsonObject
                }.getOrNull()
                else -> null
            }
            return argsObj?.str("command")?.takeIf { it.isNotBlank() }
        }
        raw.str("command")?.takeIf { it.isNotBlank() }?.let { return it }
        if (req.toolCall.title == "run_command" || req.toolCall.kind == "execute") {
            (raw.str("CommandLine") ?: raw.str("commandLine"))?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /** Returns the primary program name after stripping env assignments and `sudo`. */
    fun programOf(command: String): String? = analyzeProgram(lexShell(command))?.name

    private fun toolNameOf(req: AcpEvent.PermissionRequest): String? {
        val title = req.toolCall.title.trim()
        if (title == "call_mcp_tool") {
            val raw = req.toolCall.rawInput as? JsonObject ?: return null
            return (raw.str("ToolName") ?: raw.str("toolName"))?.trim()?.takeIf { it.isNotEmpty() }
        }
        return title.takeIf { it.isNotEmpty() }
    }

    private fun allowOnceOptionId(options: List<PermissionOption>): String? =
        options.firstOrNull { it.kind == "allow_once" }?.optionId
            ?: options.firstOrNull { it.kind == "allow_always" }?.optionId

    private data class ProgramInfo(
        val name: String,
        val hadSlash: Boolean,
        val usedSudo: Boolean,
        val usedDangerousEnv: Boolean,
    )

    private sealed interface ShellToken {
        data class Word(
            val text: String,
            val hadSlash: Boolean,
            val hadDollarOrBacktick: Boolean,
        ) : ShellToken

        data class Op(val text: String) : ShellToken
        data class Redirect(val op: String) : ShellToken
    }

    private data class LexResult(
        val tokens: List<ShellToken>,
        val hasComplexSyntax: Boolean,
        val hasUnclosedQuote: Boolean,
        val nestedScripts: List<String>,
    )

    private fun analyzeProgram(lex: LexResult): ProgramInfo? {
        val tokens = lex.tokens
        var idx = 0
        var usedSudo = false
        var usedDangerousEnv = false

        while (idx < tokens.size) {
            val tok = tokens[idx] as? ShellToken.Word ?: return null
            if (ENV_ASSIGN_RE.matches(tok.text)) {
                val envName = tok.text.substringBefore('=')
                if (isDangerousEnvName(envName)) usedDangerousEnv = true
                idx++
                continue
            }
            val base = tok.text.substringAfterLast('/')
            if (base == "sudo") {
                usedSudo = true
                idx++
                while (idx < tokens.size) {
                    val opt = tokens[idx] as? ShellToken.Word ?: return null
                    when {
                        opt.text in SUDO_ARG_FLAGS -> idx += 2
                        opt.text == "--" -> {
                            idx++
                            break
                        }
                        opt.text.startsWith("-") -> idx++
                        else -> break
                    }
                }
                continue
            }
            if (tok.hadDollarOrBacktick && (tok.text.startsWith("$") || tok.text.startsWith("`"))) {
                return null
            }
            if (base.isEmpty()) return null
            return ProgramInfo(
                name = base,
                hadSlash = tok.hadSlash,
                usedSudo = usedSudo,
                usedDangerousEnv = usedDangerousEnv,
            )
        }
        return null
    }

    private fun isDangerousEnvName(name: String): Boolean {
        val upper = name.uppercase()
        return upper.startsWith("LD_") ||
            upper.startsWith("DYLD_") ||
            upper.endsWith("_OPTIONS") ||
            upper in DANGEROUS_ENV_NAMES
    }

    private fun containsRiskyCommand(lex: LexResult, depth: Int): Boolean {
        if (depth >= MAX_NESTED_DEPTH) return true

        val tokens = lex.tokens
        for (i in tokens.indices) {
            when (val tok = tokens[i]) {
                is ShellToken.Word -> {
                    if (isRiskyWord(tok.text)) return true
                }
                is ShellToken.Redirect -> {
                    if (tok.op.contains('>')) {
                        val target = (tokens.getOrNull(i + 1) as? ShellToken.Word)?.text
                        if (target != null && (target == "/dev" || target.startsWith("/dev/"))) {
                            return true
                        }
                    }
                }
                is ShellToken.Op -> Unit
            }
        }

        for (sub in lex.nestedScripts) {
            if (containsRiskyCommand(lexShell(sub), depth + 1)) return true
        }

        // Scan shell `-c` / `eval` and script-interpreter `-c`/`-e` arguments per command segment.
        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i] as? ShellToken.Word
            if (tok != null) {
                val base = tok.text.substringAfterLast('/')
                if (base in SHELL_EXECUTORS) {
                    var j = i + 1
                    while (j < tokens.size && tokens[j] is ShellToken.Word) {
                        val arg = (tokens[j] as ShellToken.Word).text
                        if (arg == "-c" || (!arg.startsWith("--") && SHORT_C_FLAG_RE.matches(arg))) {
                            val script = (tokens.getOrNull(j + 1) as? ShellToken.Word)?.text
                            if (script != null && containsRiskyCommand(lexShell(script), depth + 1)) {
                                return true
                            }
                            j += 2
                            continue
                        }
                        if (arg.startsWith("--command=")) {
                            val script = arg.substringAfter("--command=")
                            if (containsRiskyCommand(lexShell(script), depth + 1)) return true
                        }
                        j++
                    }
                } else if (base == "eval") {
                    val parts = mutableListOf<String>()
                    var j = i + 1
                    while (j < tokens.size && tokens[j] is ShellToken.Word) {
                        parts += (tokens[j] as ShellToken.Word).text
                        j++
                    }
                    if (parts.isNotEmpty() && containsRiskyCommand(lexShell(parts.joinToString(" ")), depth + 1)) {
                        return true
                    }
                } else if (base in SCRIPT_INTERPRETERS) {
                    var j = i + 1
                    while (j < tokens.size && tokens[j] is ShellToken.Word) {
                        val arg = (tokens[j] as ShellToken.Word).text
                        if (arg == "-c" || arg == "-e") {
                            val script = (tokens.getOrNull(j + 1) as? ShellToken.Word)?.text
                            if (script != null && WORD_BOUNDARY_RISKY_RE.containsMatchIn(script)) {
                                return true
                            }
                        }
                        j++
                    }
                }
            }
            i++
        }
        return false
    }

    private fun isRiskyWord(text: String): Boolean {
        if (matchesRiskyToken(text)) return true
        if ('{' in text || ',' in text || '}' in text) {
            for (part in text.split('{', '}', ',')) {
                if (part.isNotEmpty() && matchesRiskyToken(part)) return true
            }
        }
        return false
    }

    private fun matchesRiskyToken(token: String): Boolean {
        val base = token.substringAfterLast('/')
        return base in RISKY_WORDS || base.startsWith("mkfs.")
    }

    private fun lexShell(input: String): LexResult {
        val tokens = mutableListOf<ShellToken>()
        val nestedScripts = mutableListOf<String>()
        var hasComplexSyntax = false
        var hasUnclosedQuote = false

        val word = StringBuilder()
        var hasWord = false
        var wordHadSlash = false
        var wordHadDollarOrBacktick = false

        fun flushWord() {
            if (hasWord) {
                tokens += ShellToken.Word(word.toString(), wordHadSlash, wordHadDollarOrBacktick)
                word.clear()
                hasWord = false
                wordHadSlash = false
                wordHadDollarOrBacktick = false
            }
        }

        var i = 0
        val n = input.length
        while (i < n) {
            val ch = input[i]
            when {
                ch == ' ' || ch == '\t' -> {
                    flushWord()
                    i++
                }
                ch == '\n' || ch == '\r' -> {
                    flushWord()
                    tokens += ShellToken.Op("\n")
                    hasComplexSyntax = true
                    i++
                }
                ch == ';' || ch == '(' || ch == ')' -> {
                    flushWord()
                    tokens += ShellToken.Op(ch.toString())
                    hasComplexSyntax = true
                    i++
                }
                ch == '|' -> {
                    flushWord()
                    hasComplexSyntax = true
                    if (i + 1 < n && (input[i + 1] == '|' || input[i + 1] == '&')) {
                        tokens += ShellToken.Op(input.substring(i, i + 2))
                        i += 2
                    } else {
                        tokens += ShellToken.Op("|")
                        i++
                    }
                }
                ch == '&' -> {
                    flushWord()
                    hasComplexSyntax = true
                    if (i + 1 < n && input[i + 1] == '&') {
                        tokens += ShellToken.Op("&&")
                        i += 2
                    } else if (i + 1 < n && input[i + 1] == '>') {
                        if (i + 2 < n && input[i + 2] == '>') {
                            tokens += ShellToken.Redirect("&>>")
                            i += 3
                        } else {
                            tokens += ShellToken.Redirect("&>")
                            i += 2
                        }
                    } else {
                        tokens += ShellToken.Op("&")
                        i++
                    }
                }
                ch == '>' || ch == '<' -> {
                    hasComplexSyntax = true
                    val fdPrefix = if (hasWord && word.isNotEmpty() && word.all { it.isDigit() }) {
                        val p = word.toString()
                        word.clear()
                        hasWord = false
                        wordHadSlash = false
                        wordHadDollarOrBacktick = false
                        p
                    } else {
                        flushWord()
                        ""
                    }
                    if (fdPrefix.isEmpty() && i + 1 < n && input[i + 1] == '(') {
                        val (inner, nextIdx, closed) = extractParenSub(input, i + 2)
                        if (!closed) hasUnclosedQuote = true
                        nestedScripts += inner
                        tokens += ShellToken.Op("$ch(")
                        i = nextIdx
                    } else {
                        val opEnd = when {
                            i + 2 < n && ch == '<' && input[i + 1] == '<' && input[i + 2] == '<' -> i + 3
                            i + 1 < n && (
                                input[i + 1] == ch ||
                                    input[i + 1] == '&' ||
                                    (ch == '>' && input[i + 1] == '|') ||
                                    (ch == '<' && input[i + 1] == '>')
                                ) -> i + 2
                            else -> i + 1
                        }
                        tokens += ShellToken.Redirect(fdPrefix + input.substring(i, opEnd))
                        i = opEnd
                    }
                }
                ch == '$' && i + 1 < n && input[i + 1] == '(' -> {
                    hasComplexSyntax = true
                    hasWord = true
                    wordHadDollarOrBacktick = true
                    val (inner, nextIdx, closed) = extractParenSub(input, i + 2)
                    if (!closed) hasUnclosedQuote = true
                    nestedScripts += inner
                    word.append("$(").append(inner).append(')')
                    i = nextIdx
                }
                ch == '$' && i + 1 < n && input[i + 1] == '\'' -> {
                    hasComplexSyntax = true
                    hasWord = true
                    wordHadDollarOrBacktick = true
                    val (decoded, nextIdx, closed) = readAnsiCQuoted(input, i + 2)
                    if (!closed) hasUnclosedQuote = true
                    if ('/' in decoded) wordHadSlash = true
                    word.append(decoded)
                    i = nextIdx
                }
                ch == '`' -> {
                    hasComplexSyntax = true
                    hasWord = true
                    wordHadDollarOrBacktick = true
                    val (inner, nextIdx, closed) = extractBacktickSub(input, i + 1)
                    if (!closed) hasUnclosedQuote = true
                    nestedScripts += inner
                    word.append('`').append(inner).append('`')
                    i = nextIdx
                }
                ch == '\'' -> {
                    hasWord = true
                    val close = input.indexOf('\'', i + 1)
                    if (close == -1) {
                        hasUnclosedQuote = true
                        val part = input.substring(i + 1)
                        if ('/' in part) wordHadSlash = true
                        word.append(part)
                        i = n
                    } else {
                        val part = input.substring(i + 1, close)
                        if ('/' in part) wordHadSlash = true
                        word.append(part)
                        i = close + 1
                    }
                }
                ch == '"' -> {
                    hasWord = true
                    i++
                    var closed = false
                    while (i < n) {
                        val c = input[i]
                        when {
                            c == '"' -> {
                                closed = true
                                i++
                                break
                            }
                            c == '\\' -> {
                                if (i + 1 < n) {
                                    val next = input[i + 1]
                                    if (next == '"' || next == '\\' || next == '$' || next == '`') {
                                        word.append(next)
                                    } else if (next != '\n') {
                                        if (next == '/') wordHadSlash = true
                                        word.append('\\').append(next)
                                    }
                                    i += 2
                                } else {
                                    hasUnclosedQuote = true
                                    i++
                                }
                            }
                            c == '$' && i + 1 < n && input[i + 1] == '(' -> {
                                hasComplexSyntax = true
                                wordHadDollarOrBacktick = true
                                val (inner, nextIdx, subClosed) = extractParenSub(input, i + 2)
                                if (!subClosed) hasUnclosedQuote = true
                                nestedScripts += inner
                                word.append("$(").append(inner).append(')')
                                i = nextIdx
                            }
                            c == '`' -> {
                                hasComplexSyntax = true
                                wordHadDollarOrBacktick = true
                                val (inner, nextIdx, subClosed) = extractBacktickSub(input, i + 1)
                                if (!subClosed) hasUnclosedQuote = true
                                nestedScripts += inner
                                word.append('`').append(inner).append('`')
                                i = nextIdx
                            }
                            else -> {
                                if (c == '/') wordHadSlash = true
                                if (c == '$') wordHadDollarOrBacktick = true
                                word.append(c)
                                i++
                            }
                        }
                    }
                    if (!closed) hasUnclosedQuote = true
                }
                ch == '\\' -> {
                    hasWord = true
                    if (i + 1 < n) {
                        val next = input[i + 1]
                        if (next != '\n') {
                            if (next == '/') wordHadSlash = true
                            word.append(next)
                        }
                        i += 2
                    } else {
                        hasUnclosedQuote = true
                        i++
                    }
                }
                else -> {
                    hasWord = true
                    if (ch == '/') wordHadSlash = true
                    if (ch == '$') wordHadDollarOrBacktick = true
                    word.append(ch)
                    i++
                }
            }
        }
        flushWord()
        return LexResult(tokens, hasComplexSyntax, hasUnclosedQuote, nestedScripts)
    }

    private data class SubScan(val content: String, val nextIndex: Int, val closed: Boolean)

    private fun extractParenSub(input: String, start: Int): SubScan {
        var i = start
        val n = input.length
        var depth = 1
        var inSingle = false
        var inDouble = false
        while (i < n) {
            val c = input[i]
            when {
                inSingle -> if (c == '\'') inSingle = false
                inDouble -> when (c) {
                    '\\' -> if (i + 1 < n) i++
                    '"' -> inDouble = false
                    '$' -> if (i + 1 < n && input[i + 1] == '(') {
                        depth++
                        i++
                    }
                }
                c == '\\' -> if (i + 1 < n) i++
                c == '\'' -> inSingle = true
                c == '"' -> inDouble = true
                c == '(' -> depth++
                c == ')' -> {
                    depth--
                    if (depth == 0) {
                        return SubScan(input.substring(start, i), i + 1, closed = true)
                    }
                }
            }
            i++
        }
        return SubScan(input.substring(start), n, closed = false)
    }

    private fun extractBacktickSub(input: String, start: Int): SubScan {
        val out = StringBuilder()
        var i = start
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c == '\\' && i + 1 < n) {
                val next = input[i + 1]
                if (next == '`' || next == '\\' || next == '$') {
                    out.append(next)
                } else {
                    out.append('\\').append(next)
                }
                i += 2
                continue
            }
            if (c == '`') {
                return SubScan(out.toString(), i + 1, closed = true)
            }
            out.append(c)
            i++
        }
        return SubScan(out.toString(), n, closed = false)
    }

    private fun readAnsiCQuoted(input: String, start: Int): SubScan {
        val out = StringBuilder()
        var i = start
        val n = input.length
        while (i < n) {
            val c = input[i]
            if (c == '\'') {
                return SubScan(out.toString(), i + 1, closed = true)
            }
            if (c == '\\' && i + 1 < n) {
                when (val esc = input[i + 1]) {
                    'x' -> {
                        val hex = input.substring(i + 2).take(2).takeWhile { it in "0123456789abcdefABCDEF" }
                        if (hex.isNotEmpty()) {
                            out.append(hex.toInt(16).toChar())
                            i += 2 + hex.length
                            continue
                        }
                    }
                    'u' -> {
                        val hex = input.substring(i + 2).take(4).takeWhile { it in "0123456789abcdefABCDEF" }
                        if (hex.isNotEmpty()) {
                            out.append(hex.toInt(16).toChar())
                            i += 2 + hex.length
                            continue
                        }
                    }
                    'n' -> { out.append('\n'); i += 2; continue }
                    'r' -> { out.append('\r'); i += 2; continue }
                    't' -> { out.append('\t'); i += 2; continue }
                    '\\', '\'', '"' -> { out.append(esc); i += 2; continue }
                }
                if (input[i + 1] in '0'..'7') {
                    val oct = input.substring(i + 1).take(3).takeWhile { it in '0'..'7' }
                    out.append(oct.toInt(8).toChar())
                    i += 1 + oct.length
                    continue
                }
                out.append(input[i + 1])
                i += 2
                continue
            }
            out.append(c)
            i++
        }
        return SubScan(out.toString(), n, closed = false)
    }
}
