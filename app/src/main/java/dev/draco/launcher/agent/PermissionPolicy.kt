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
 * Only plain single-command shell invocations whose program is in [SAFE_AUTO_PROGRAMS] (with no
 * `--` flags) may ever be remembered (`prog:<program>`) or auto-allowed (`allow_once`). Anything
 * complex, obfuscated, path-qualified, env-prefixed, or containing risky commands falls back to
 * [PolicyDecision.AlwaysAsk]; other simple non-risky programs fall back to [PolicyDecision.Ask]
 * with a null key.
 *
 * Non-shell tools (file reads, searches, fetches, anything else) always ask without "Always allow";
 * `tool:` allow-list keys are ignored. `phone_shell` is only unwrapped for the relay (`draco-phone`).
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
        "unlink",
        "rmdir",
        "truncate",
        "shred",
        "termux-share",
        "termux-camera-photo",
        "termux-microphone-record",
        "kill",
        "pkill",
        "killall",
    )

    private const val RELAY_SERVER = "draco-phone"

    /** A wrapper without a server field is the relay only for these (agy's older shape). */
    private val RELAY_TOOLS = setOf("find_files", "read_file_text", "phone_shell")
    private val SERVER_FIELDS = listOf("ServerName", "serverName", "server_name")
    private val SHELL_NAMES = setOf("phone_shell", "run_command", "execute")
    /** A `tool:` key only ever auto-allows reads under shared storage. */
    private val SHELL_WRAPPER_TOOLS = setOf("phone_shell", "run_command", "call_mcp_tool", "execute")

    private val SAFE_AUTO_PROGRAMS = setOf(
        "termux-battery-status",
        "termux-wifi-connectioninfo",
        "termux-telephony-deviceinfo",
        "termux-audio-info",
        "termux-info",
        "termux-notification-list",
        "ls",
        "cat",
        "head",
        "tail",
        "wc",
        "stat",
        "du",
        "df",
        "uptime",
        "whoami",
        "id",
        "uname",
        "pwd",
        "grep",
        "basename",
        "dirname",
        "realpath",
        "nproc",
        "free",
        "getprop",
    )

    private val SUDO_ARG_FLAGS = setOf("-u", "-g", "-C", "-p", "-h", "-r", "-t", "-U", "-T")
    private val ENV_ASSIGN_RE = Regex("^[A-Za-z_][A-Za-z0-9_]*=.*", RegexOption.DOT_MATCHES_ALL)
    private val WORD_BOUNDARY_RISKY_RE = Regex(
        "(?:^|[^A-Za-z0-9_-])(" +
            RISKY_WORDS.joinToString("|") { Regex.escape(it) } +
            "|mkfs\\.[A-Za-z0-9_+-]+)(?=$|[^A-Za-z0-9_-])",
        RegexOption.IGNORE_CASE,
    )
    private val DEV_REDIRECT_RE = Regex(">>?\\s*/+dev(?:/|\\s|$)")
    private val DEV_PATH_RE = Regex("^/+dev(?:/|$)")

    private data class SimpleCommand(val program: String, val args: List<String>)

    fun decide(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision {
        val shellCmd = shellCommandOf(req)
        if (shellCmd != null) {
            return decideShell(shellCmd, req.options, allowList)
        }

        val toolName = toolNameOf(req)
        val isShellTool = toolName in SHELL_WRAPPER_TOOLS ||
            req.toolCall.kind == "execute" ||
            (isMcpWrapper(req) && toolName == null)
        if (isShellTool) {
            return PolicyDecision.AlwaysAsk
        }
        // Every non-shell tool (file reads included) asks each time: no always-allow, and stored
        // `tool:` keys are ignored. Argument-based scoping proved too easy to decoy.
        return PolicyDecision.Ask(null)
    }

    private fun wrapperArgsOf(raw: JsonObject): JsonObject? =
        when (val argsElem = raw["Arguments"] ?: raw["arguments"]) {
            is JsonObject -> argsElem
            is JsonPrimitive if argsElem.isString -> runCatching {
                AcpProtocol.json.parseToJsonElement(argsElem.content) as? JsonObject
            }.getOrNull()
            else -> null
        }

    /**
     * Whether the wrapper targets the relay. An explicit server field (any spelling) must say
     * [RELAY_SERVER]; an absent one counts only for the relay's own tool names (agy's older shape).
     */
    private fun isRelayServer(raw: JsonObject): Boolean {
        val fields = SERVER_FIELDS.filter { raw.containsKey(it) }
        if (fields.isEmpty()) {
            val toolName = (raw.str("ToolName") ?: raw.str("toolName"))?.trim()
            return toolName in RELAY_TOOLS
        }
        return fields.all { raw.str(it)?.trim() == RELAY_SERVER }
    }

    private fun decideShell(
        shellCmd: String,
        options: List<PermissionOption>,
        allowList: Set<String>,
    ): PolicyDecision {
        val simple = parseSimpleCommand(shellCmd) ?: return PolicyDecision.AlwaysAsk

        if (isRiskyName(simple.program) || WORD_BOUNDARY_RISKY_RE.containsMatchIn(simple.program)) {
            return PolicyDecision.AlwaysAsk
        }
        for (arg in simple.args) {
            if (
                isRiskyName(arg) ||
                isRiskyName(arg.substringAfterLast('/')) ||
                WORD_BOUNDARY_RISKY_RE.containsMatchIn(arg) ||
                DEV_REDIRECT_RE.containsMatchIn(arg)
            ) {
                return PolicyDecision.AlwaysAsk
            }
        }
        if (
            simple.program !in SAFE_AUTO_PROGRAMS ||
            simple.args.any { it.startsWith("--") || DEV_PATH_RE.containsMatchIn(it) }
        ) {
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
        if (isMcpWrapper(req)) {
            // Another MCP server's phone_shell/run_command is not ours: no command, so it always asks.
            if (!isRelayServer(raw)) return null
            val toolName = (raw.str("ToolName") ?: raw.str("toolName"))?.trim()
            val argsObj = wrapperArgsOf(raw) ?: return null
            return when (toolName) {
                "phone_shell" -> argsObj.str("command")?.takeIf { it.isNotBlank() }
                "run_command", "execute" -> (
                    argsObj.str("CommandLine")
                        ?: argsObj.str("commandLine")
                        ?: argsObj.str("command")
                    )?.takeIf { it.isNotBlank() }
                else -> null
            }
        }
        // Only shell tools carry a command; another tool's "command" field is just data.
        val isShell = req.toolCall.kind == "execute" || title in SHELL_NAMES || req.toolCall.name in SHELL_NAMES
        if (!isShell) return null
        if (title == "run_command" || req.toolCall.name == "run_command" || req.toolCall.kind == "execute") {
            (raw.str("CommandLine") ?: raw.str("commandLine"))?.takeIf { it.isNotBlank() }?.let { return it }
        }
        raw.str("command")?.takeIf { it.isNotBlank() }?.let { return it }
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

    /** The tool being called: the MCP tool inside `call_mcp_tool`, else the tool title. */
    fun toolNameOf(req: AcpEvent.PermissionRequest): String? {
        if (isMcpWrapper(req)) {
            val raw = req.toolCall.rawInput as? JsonObject ?: return null
            return (raw.str("ToolName") ?: raw.str("toolName"))?.trim()?.takeIf { it.isNotEmpty() }
        }
        // agy's `name` is the tool id; its title is display text such as "File <path>".
        return req.toolCall.name ?: req.toolCall.title.trim().takeIf { it.isNotEmpty() }
    }

    /**
     * agy's MCP wrapper: title `call_mcp_tool` (older shape), or `name: "call_mcp_tool"` with title
     * "MCP Tool <tool>" (captured from `agy acp` on-device).
     */
    private fun isMcpWrapper(req: AcpEvent.PermissionRequest): Boolean =
        req.toolCall.title.trim() == "call_mcp_tool" || req.toolCall.name == "call_mcp_tool"

    private fun allowOnceOptionId(options: List<PermissionOption>): String? =
        options.firstOrNull { it.kind == "allow_once" }?.optionId

    private fun isRiskyName(name: String): Boolean {
        val lower = name.lowercase().trimEnd('.', '-')
        return lower in RISKY_WORDS || lower.startsWith("mkfs.")
    }

    private fun isPlainProgChar(c: Char): Boolean =
        c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' || c in "._,:@%+-"

    private fun isPlainArgChar(c: Char): Boolean =
        isPlainProgChar(c) || c == '/' || c == '='

    private fun parseSimpleCommand(command: String): SimpleCommand? {
        val s = command.trim { it == ' ' }
        if (s.isEmpty()) return null
        val n = s.length
        var i = 0

        while (i < n && s[i] != ' ') {
            if (!isPlainProgChar(s[i])) return null
            i++
        }
        if (i == 0) return null
        val program = s.substring(0, i)

        val args = mutableListOf<String>()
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
                args += inner
                i = close + 1
            } else {
                val start = i
                while (i < n && s[i] != ' ') {
                    if (!isPlainArgChar(s[i])) return null
                    i++
                }
                args += s.substring(start, i)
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
