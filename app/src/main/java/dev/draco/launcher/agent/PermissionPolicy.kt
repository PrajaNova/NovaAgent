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
 * Evaluates ACP permission requests using a strict allow-side simple-command check.
 *
 * Only plain single-command shell invocations with safe characters and non-executor programs
 * may ever be remembered (`prog:<program>`) or auto-allowed (`allow_once`). Anything complex,
 * obfuscated, path-qualified, env-prefixed, or containing risky commands falls back to [PolicyDecision.AlwaysAsk].
 */
object PermissionPolicy {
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
    private val SHELL_WRAPPER_TOOLS = setOf("phone_shell", "run_command", "call_mcp_tool", "execute")

    private val EXECUTOR_CAPABLE_PROGRAMS = setOf(
        "sh", "bash", "zsh", "dash", "ash", "ksh", "mksh", "csh", "tcsh", "fish",
        "env", "nohup", "timeout", "nice", "ionice", "stdbuf", "setsid", "time", "flock",
        "xargs", "find", "fd", "busybox", "toybox", "su", "sudo", "doas",
        "eval", "exec", "command", "builtin", ".", "source", "watch",
        "awk", "gawk", "mawk", "nawk", "sed",
        "git", "tar", "curl", "wget", "ssh", "scp", "rsync", "sqlite3", "tee",
        "cp", "mv", "chmod", "chown", "ln", "install", "make", "npm", "npx",
        "termux-open", "termux-open-url", "termux-am", "termux-am-socket", "xdg-open",
        "nc", "ncat", "netcat", "socat", "chroot",
    )

    private val EXECUTOR_CAPABLE_PREFIXES = listOf(
        "python", "perl", "ruby", "node", "php", "lua", "pip",
    )

    private val SUDO_ARG_FLAGS = setOf("-u", "-g", "-C", "-p", "-h", "-r", "-t", "-U", "-T")
    private val ENV_ASSIGN_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)
    private val WORD_BOUNDARY_RISKY_RE = Regex(
        "(?:^|[^A-Za-z0-9_-])(" +
            RISKY_WORDS.joinToString("|") { Regex.escape(it) } +
            "|mkfs\\.[A-Za-z0-9_+-]+)(?=$|[^A-Za-z0-9_-])",
    )
    private val DEV_REDIRECT_RE = Regex("(?:^|\\s)[0-9&]*>>?\\s*/+dev(?:/|\\s|$)")

    private data class Arg(val value: String, val isQuoted: Boolean)
    private data class SimpleCommand(val program: String, val args: List<Arg>)

    fun decide(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision {
        val shellCmd = shellCommandOf(req)
        if (shellCmd != null) {
            return decideShell(shellCmd, req.options, allowList)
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

    private fun decideShell(
        shellCmd: String,
        options: List<PermissionOption>,
        allowList: Set<String>,
    ): PolicyDecision {
        val simple = parseSimpleCommand(shellCmd) ?: return PolicyDecision.AlwaysAsk
        val executorCapable = isExecutorCapable(simple.program)

        if (isRiskyName(simple.program)) {
            return PolicyDecision.AlwaysAsk
        }
        for (arg in simple.args) {
            if (isRiskyName(arg.value)) {
                return PolicyDecision.AlwaysAsk
            }
            if (executorCapable && isRiskyName(arg.value.substringAfterLast('/'))) {
                return PolicyDecision.AlwaysAsk
            }
            if (executorCapable && arg.isQuoted && (
                    WORD_BOUNDARY_RISKY_RE.containsMatchIn(arg.value) ||
                        DEV_REDIRECT_RE.containsMatchIn(arg.value)
                    )
            ) {
                return PolicyDecision.AlwaysAsk
            }
        }
        if (executorCapable) {
            return PolicyDecision.Ask(null)
        }

        val key = "prog:${simple.program}"
        if (key in allowList) {
            val optionId = allowOnceOptionId(options)
            if (optionId != null) return PolicyDecision.AutoAllow(optionId)
        }
        return PolicyDecision.Ask(key)
    }

    /**
     * Extracts the shell command string from ACP `rawInput` or agy's `phone_shell` / `run_command` shapes.
     */
    fun shellCommandOf(req: AcpEvent.PermissionRequest): String? {
        val raw = req.toolCall.rawInput as? JsonObject ?: return null
        val title = req.toolCall.title.trim()
        if (title == "call_mcp_tool") {
            val toolName = (raw.str("ToolName") ?: raw.str("toolName"))?.trim()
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
        if (title == "run_command" || req.toolCall.kind == "execute") {
            (raw.str("CommandLine") ?: raw.str("commandLine"))?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    /** Returns the primary program name after stripping env assignments and `sudo`, for display. */
    fun programOf(command: String): String? {
        val words = splitDisplayWords(command)
        var idx = 0
        while (idx < words.size) {
            val word = words[idx]
            if (ENV_ASSIGN_RE.matches(word)) {
                idx++
                continue
            }
            val base = word.substringAfterLast('/')
            if (base == "sudo") {
                idx++
                while (idx < words.size) {
                    val opt = words[idx]
                    when {
                        opt in SUDO_ARG_FLAGS -> idx += 2
                        opt == "--" -> {
                            idx++
                            break
                        }
                        opt.startsWith("-") -> idx++
                        else -> break
                    }
                }
                continue
            }
            return base.takeIf { it.isNotEmpty() }
        }
        return null
    }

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

    private fun isRiskyName(name: String): Boolean =
        name in RISKY_WORDS || name.startsWith("mkfs.")

    private fun isExecutorCapable(program: String): Boolean =
        program in EXECUTOR_CAPABLE_PROGRAMS || EXECUTOR_CAPABLE_PREFIXES.any { program.startsWith(it) }

    private fun isPlainProgChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "._,:@%+-"

    private fun isPlainArgChar(c: Char): Boolean =
        isPlainProgChar(c) || c == '/' || c == '='

    private fun parseSimpleCommand(command: String): SimpleCommand? {
        val s = command.trim()
        if (s.isEmpty()) return null
        val n = s.length
        var i = 0

        while (i < n && s[i] != ' ') {
            if (!isPlainProgChar(s[i])) return null
            i++
        }
        if (i == 0) return null
        val program = s.substring(0, i)

        val args = mutableListOf<Arg>()
        while (i < n) {
            if (s[i] != ' ') return null
            while (i < n && s[i] == ' ') i++
            if (i >= n) break

            val ch = s[i]
            if (ch == '\'' || ch == '"') {
                val close = s.indexOf(ch, i + 1)
                if (close == -1) return null
                if (close + 1 < n && s[close + 1] != ' ') return null
                val inner = s.substring(i + 1, close)
                for (c in inner) {
                    if (c in "$`\\\"'\u0000") return null
                }
                args += Arg(inner, isQuoted = true)
                i = close + 1
            } else {
                val start = i
                while (i < n && s[i] != ' ') {
                    if (!isPlainArgChar(s[i])) return null
                    i++
                }
                args += Arg(s.substring(start, i), isQuoted = false)
            }
        }
        return SimpleCommand(program, args)
    }

    private fun splitDisplayWords(input: String): List<String> {
        val words = mutableListOf<String>()
        val cur = StringBuilder()
        var hasWord = false
        var i = 0
        val n = input.length

        fun flush() {
            if (hasWord) {
                words += cur.toString()
                cur.clear()
                hasWord = false
            }
        }

        while (i < n) {
            when (val ch = input[i]) {
                ' ', '\t', '\n', '\r', ';', '|', '&', '(', ')', '<', '>' -> {
                    flush()
                    i++
                }
                '\'' -> {
                    hasWord = true
                    val close = input.indexOf('\'', i + 1)
                    if (close == -1) {
                        cur.append(input.substring(i + 1))
                        i = n
                    } else {
                        cur.append(input.substring(i + 1, close))
                        i = close + 1
                    }
                }
                '"' -> {
                    hasWord = true
                    i++
                    while (i < n && input[i] != '"') {
                        if (input[i] == '\\' && i + 1 < n) {
                            cur.append(input[i + 1])
                            i += 2
                        } else {
                            cur.append(input[i])
                            i++
                        }
                    }
                    if (i < n) i++
                }
                '\\' -> {
                    hasWord = true
                    if (i + 1 < n) {
                        cur.append(input[i + 1])
                        i += 2
                    } else {
                        i++
                    }
                }
                else -> {
                    hasWord = true
                    cur.append(ch)
                    i++
                }
            }
        }
        flush()
        return words
    }
}
