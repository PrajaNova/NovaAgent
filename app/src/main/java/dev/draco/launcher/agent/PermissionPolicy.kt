package dev.draco.launcher.agent

import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.AcpProtocol
import dev.draco.launcher.agent.acp.JsonDuplicateKeys
import dev.draco.launcher.agent.acp.PermissionOption
import dev.draco.launcher.agent.acp.str
import java.text.Normalizer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Decision produced by [PermissionPolicy] for an incoming ACP tool permission request. */
sealed interface PolicyDecision {
    data class AutoAllow(val optionId: String) : PolicyDecision

    /**
     * Null [allowAlwaysKey] hides the "Always allow" action. A safe pipeline's key lists every program,
     * space-separated (`prog:ls prog:grep`); [PermissionPolicy.keysOf] splits it into the keys to remember.
     */
    data class Ask(val allowAlwaysKey: String?) : PolicyDecision

    data object AlwaysAsk : PolicyDecision
}

/**
 * Evaluates ACP permission requests using a strict allow-side simple-command check.
 *
 * Only plain shell commands whose program is in [SAFE_AUTO_PROGRAMS] (with no `--` flags and read-only
 * arguments) may ever be remembered (`prog:<program>`) or auto-allowed (`allow_once`), alone or as a
 * pipeline of up to [MAX_PIPE_SEGMENTS] such commands joined by single `|` (every program's key needed).
 * Anything complex, obfuscated, path-qualified, env-prefixed, or containing risky commands falls back to
 * [PolicyDecision.AlwaysAsk]; other simple non-risky programs fall back to [PolicyDecision.Ask] with a
 * null key.
 *
 * File reads in shared storage (`/sdcard`, `/storage/emulated/0`) may be remembered per tool
 * (`tool:<name>@shared`) only for tools in [FILE_TOOL_SCHEMAS], whose arguments must match agy's real
 * shape exactly: known keys only, every value of the expected type, every path absolute and plain.
 * Every other non-shell tool always asks without "Always allow"; bare `tool:<name>` keys are ignored.
 * `phone_shell` and the relay file tools are only trusted from the relay (`draco-phone`).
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
    /** Tools that run shell commands; without an extractable command they always ask. */
    private val SHELL_WRAPPER_TOOLS = setOf("phone_shell", "run_command", "call_mcp_tool", "execute")

    /** Longest pipeline that may be remembered or auto-allowed. */
    private const val MAX_PIPE_SEGMENTS = 4

    private val SAFE_AUTO_PROGRAMS = setOf(
        "termux-battery-status",
        "termux-wifi-connectioninfo",
        "termux-telephony-deviceinfo",
        "termux-audio-info",
        "termux-info",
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
        // Read-only text tools; their arguments are checked in [argsAreReadOnly] (sort -o / uniq OUTPUT write).
        "sort",
        "uniq",
        "nl",
    )

    private val WORD_BOUNDARY_RISKY_RE = Regex(
        "(?:^|[^A-Za-z0-9_-])(" +
            RISKY_WORDS.joinToString("|") { Regex.escape(it) } +
            "|mkfs\\.[A-Za-z0-9_+-]+)(?=$|[^A-Za-z0-9_-])",
        RegexOption.IGNORE_CASE,
    )
    private val DEV_REDIRECT_RE = Regex(">>?\\s*/+dev(?:/|\\s|$)")
    private val DEV_PATH_RE = Regex("^/+dev(?:/|$)")

    private data class SimpleCommand(val program: String, val args: List<String>)

    /** How one shell command (or pipeline segment) fares on its own. */
    private sealed interface Verdict {
        /** Not a plain simple command, or risky: always asks. */
        data object Unsafe : Verdict

        /** Simple and not risky, but not a remembered-able read-only program/argument list. */
        data object NotRemembered : Verdict

        /** Safe program, but it touches a path outside shared storage: Allow once only, never auto-allowed. */
        data object Unscoped : Verdict

        data class Safe(val program: String) : Verdict
    }

    fun decide(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision {
        val shellCmd = shellCommandOf(req)
        val toolName = toolNameOf(req)
        val isShellTool = toolName in SHELL_WRAPPER_TOOLS ||
            req.toolCall.kind == "execute" ||
            (isMcpWrapper(req) && toolName == null)

        // A repeated JSON key means the parsed values may not be the ones that run.
        if (req.duplicateKeys) {
            val claimsFileTool = toolName in FILE_TOOL_NAMES && shellCmd == null
            return if ((shellCmd != null || isShellTool) && !claimsFileTool) PolicyDecision.AlwaysAsk else PolicyDecision.Ask(null)
        }

        if (shellCmd != null) {
            val decision = decideShell(shellCmd, req.options, allowList)
            // Fields beyond the command (a cwd, env, timeouts) may change what runs: Allow once only.
            if (decision != PolicyDecision.AlwaysAsk && !shellEnvelopeIsKnown(req)) return PolicyDecision.Ask(null)
            return decision
        }

        decideFileTool(req, allowList)?.let { return it }

        if (isShellTool) {
            return PolicyDecision.AlwaysAsk
        }
        // Every other non-shell tool asks each time, without "Always allow".
        return PolicyDecision.Ask(null)
    }

    /** The keys a prompt's "Always allow" remembers: one per program for a pipeline. */
    fun keysOf(alwaysKey: String): List<String> = alwaysKey.split(' ').filter { it.isNotEmpty() }

    /** Text after "Always allow" on a prompt: "ls, grep, head" or "read_file in phone storage". */
    fun alwaysLabelOf(alwaysKey: String): String {
        scopedToolOf(alwaysKey)?.let { return "$it in phone storage" }
        val programs = keysOf(alwaysKey).map { it.substringAfter(':') }
        val scope = if (programs.any { it in FILE_READING_PROGRAMS }) SCOPE_LABEL else ""
        return programs.joinToString(", ") + scope
    }

    /** A remembered key as shown in Settings. */
    fun describeAllowKey(key: String): String {
        if (key.startsWith(PROG_KEY_PREFIX) && key.removePrefix(PROG_KEY_PREFIX) in FILE_READING_PROGRAMS) {
            return key.removePrefix(PROG_KEY_PREFIX) + SCOPE_LABEL
        }
        val tool = scopedToolOf(key) ?: return key
        val verb = if (tool == "find_files") "search" else "read"
        return "agy may $verb files in phone storage ($tool)"
    }

    /** Whether [key] is a scoped file-tool key the policy can honour (`tool:<name>@shared`). */
    fun isScopedToolKey(key: String): Boolean = scopedToolOf(key) != null

    private fun scopedToolOf(key: String): String? {
        if (!key.startsWith(TOOL_KEY_PREFIX) || !key.endsWith(SHARED_KEY_SUFFIX)) return null
        val name = key.substring(TOOL_KEY_PREFIX.length, key.length - SHARED_KEY_SUFFIX.length)
        return name.takeIf { it in FILE_TOOL_SCHEMAS }
    }

    private fun wrapperArgsOf(raw: JsonObject): JsonObject? =
        when (val argsElem = raw["Arguments"] ?: raw["arguments"]) {
            is JsonObject -> argsElem
            // A JSON-string payload that repeats a key may run a different value than the one parsed here.
            is JsonPrimitive if argsElem.isString && !JsonDuplicateKeys.hasDuplicateKeys(argsElem.content) -> runCatching {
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
        val segments = splitPipeline(shellCmd) ?: return PolicyDecision.AlwaysAsk
        if (segments.size == 1) {
            return when (val v = verdictOf(shellCmd)) {
                Verdict.Unsafe -> PolicyDecision.AlwaysAsk
                Verdict.NotRemembered, Verdict.Unscoped -> PolicyDecision.Ask(null)
                is Verdict.Safe -> rememberedOrAsk(listOf(v.program), options, allowList)
            }
        }
        // A pipeline counts only when every segment is itself a safe, read-only command; anything else
        // in a pipeline stays as before (complex: always asks).
        val verdicts = segments.map { seg ->
            verdictOf(seg).takeIf { it is Verdict.Safe || it == Verdict.Unscoped } ?: return PolicyDecision.AlwaysAsk
        }
        if (segments.size > MAX_PIPE_SEGMENTS) return PolicyDecision.AlwaysAsk
        if (Verdict.Unscoped in verdicts) return PolicyDecision.Ask(null)
        val programs = verdicts.map { (it as Verdict.Safe).program }
        return rememberedOrAsk(programs.distinct(), options, allowList)
    }

    /** agy's native run_command keys (captured on-device); a cwd key must be a plain shared-storage path. */
    private val NATIVE_SHELL_KEYS = setOf("CommandLine", "WaitMsBeforeAsync", "toolSummary")
    private val CWD_KEYS = setOf("Cwd", "cwd", "workdir")
    private val RELAY_SHELL_ARG_KEYS = setOf("command")

    /**
     * Whether a shell request has only the envelope keys seen from agy: native run_command/execute keys
     * (plus a shared-storage cwd), or the relay's phone_shell wrapper whose Arguments hold just `command`.
     */
    private fun shellEnvelopeIsKnown(req: AcpEvent.PermissionRequest): Boolean {
        val call = req.toolCall
        val raw = call.rawInput as? JsonObject ?: return false
        if (call.args != null && call.args != raw) return false
        if (isMcpWrapper(req)) {
            if (!WRAPPER_KEYS.containsAll(raw.keys)) return false
            val server = raw["ServerName"]
            if (server != null && (server !is JsonPrimitive || !server.isString || server.content != RELAY_SERVER)) {
                return false
            }
            val tool = (raw["ToolName"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return false
            val args = raw["Arguments"] as? JsonObject ?: return false
            return when (tool) {
                "phone_shell" -> args.keys == RELAY_SHELL_ARG_KEYS
                "run_command", "execute" -> server != null && nativeShellArgsOk(args)
                else -> false
            }
        }
        return nativeShellArgsOk(raw)
    }

    private fun nativeShellArgsOk(obj: JsonObject): Boolean {
        if ("CommandLine" !in obj) return false
        return obj.all { (k, v) ->
            k in NATIVE_SHELL_KEYS ||
                (k in CWD_KEYS && v is JsonPrimitive && v.isString && isSharedStoragePath(dropTrailingSlash(v.content)))
        }
    }

    private fun dropTrailingSlash(p: String): String = if (p.length > 1 && p.endsWith("/")) p.dropLast(1) else p

    private fun rememberedOrAsk(
        programs: List<String>,
        options: List<PermissionOption>,
        allowList: Set<String>,
    ): PolicyDecision {
        val keys = programs.map { "prog:$it" }
        if (keys.all { it in allowList }) {
            val optionId = allowOnceOptionId(options)
            if (optionId != null) return PolicyDecision.AutoAllow(optionId)
        }
        return PolicyDecision.Ask(keys.joinToString(" "))
    }

    private fun verdictOf(command: String): Verdict {
        val simple = parseSimpleCommand(command) ?: return Verdict.Unsafe

        if (isRiskyName(simple.program) || WORD_BOUNDARY_RISKY_RE.containsMatchIn(simple.program)) {
            return Verdict.Unsafe
        }
        for (arg in simple.args) {
            if (
                isRiskyName(arg) ||
                isRiskyName(arg.substringAfterLast('/')) ||
                WORD_BOUNDARY_RISKY_RE.containsMatchIn(arg) ||
                DEV_REDIRECT_RE.containsMatchIn(arg)
            ) {
                return Verdict.Unsafe
            }
        }
        if (
            simple.program !in SAFE_AUTO_PROGRAMS ||
            simple.args.any { it.startsWith("--") || DEV_PATH_RE.containsMatchIn(it) } ||
            !argsAreReadOnly(simple)
        ) {
            return Verdict.NotRemembered
        }
        if (!argsAreScoped(simple)) return Verdict.Unscoped
        return Verdict.Safe(simple.program)
    }

    /** Programs that read files or directories; their "Always allow" covers phone storage only. */
    private val FILE_READING_PROGRAMS = setOf(
        "ls", "cat", "head", "tail", "wc", "stat", "du", "grep", "realpath", "sort", "uniq", "nl",
    )
    private val SCOPE_LABEL = " (phone storage only)"
    private val FLAG_DOT_PATH_RE = Regex("^-[A-Za-z]*\\.")
    /** grep flags that take a value (attached or as the next argument). */
    private const val GREP_VALUE_FLAGS = "efmABCdD"
    /** grep short flags known to take no value; any other letter (e.g. GNU's hidden `-X MATCHER`) → not scoped. */
    private const val GREP_PLAIN_FLAGS = "EFGPivwxyclLnhHoqsrRIzZabTUu"

    /**
     * Owner policy: secrets are never auto-shared. Every path-like argument (contains `/`, or starts with
     * `.` or `~`) must be relative without dot segments, or a plain shared-storage path; no argument may
     * start with an `Android` segment (app data). Recursive listing/search may not cover a shared-storage
     * root (it holds `Android/`), and recursive grep must name a shared-storage directory besides the
     * pattern (bare `grep -r` searches the relay's cwd).
     */
    private fun argsAreScoped(cmd: SimpleCommand): Boolean {
        for (arg in cmd.args) {
            if (arg.startsWith("-")) {
                if ('/' in arg || FLAG_DOT_PATH_RE.containsMatchIn(arg)) return false
                continue
            }
            if (!isScopedPathArg(arg)) return false
        }
        val flags = cmd.args.filter { it.startsWith("-") && it.length > 1 }
        val operands = cmd.args.filter { !it.startsWith("-") || it.length == 1 }
        return when (cmd.program) {
            "ls" -> flags.none { 'R' in it } || recursiveOperandsOk(operands)
            // du walks recursively unless -s; even without -a it lists hidden folders and Android/ subtrees.
            "du" -> flags.any { 's' in it } && flags.none { 'a' in it } || recursiveOperandsOk(operands)
            "grep" -> grepIsScoped(cmd.args)
            else -> true
        }
    }

    /** A recursive walk needs explicit operands, none of them a shared-storage root. */
    private fun recursiveOperandsOk(operands: List<String>): Boolean =
        operands.isNotEmpty() && operands.none { isSharedRoot(it) }

    private fun isSharedRoot(arg: String): Boolean = arg.trimEnd('/') in SHARED_ROOTS

    private fun grepIsScoped(args: List<String>): Boolean {
        var recursive = false
        var patternGiven = false
        val operands = mutableListOf<String>()
        var i = 0
        while (i < args.size) {
            val a = args[i]
            if (a.startsWith("-") && a.length > 1) {
                var j = 1
                while (j < a.length) {
                    val c = a[j]
                    if (c !in GREP_PLAIN_FLAGS && c !in GREP_VALUE_FLAGS) return false
                    if (c == 'r' || c == 'R') recursive = true
                    if (c in GREP_VALUE_FLAGS) {
                        // Every -d/-D action is treated as recursive (`-d recurse`).
                        if (c == 'd' || c == 'D') recursive = true
                        if (c == 'e' || c == 'f') patternGiven = true
                        if (j == a.length - 1) i++ // value is the next argument
                        break
                    }
                    j++
                }
            } else {
                operands += a
            }
            i++
        }
        if (!recursive) return true
        val files = if (patternGiven) operands else operands.drop(1)
        return files.any { it.startsWith("/") } && files.all { it.startsWith("/") && !isSharedRoot(it) }
    }

    private fun isScopedPathArg(arg: String): Boolean {
        if (arg.startsWith("~")) return false
        if (arg.startsWith("/")) {
            // Shared storage holds no device nodes, so `/sdcard/dev/x` is a plain folder.
            return isSharedStoragePath(dropTrailingSlash(arg))
        }
        // Relative: the cwd may be a shared-storage root, whose `Android/` holds app data.
        if (!Normalizer.isNormalized(arg, Normalizer.Form.NFKC)) return false
        if (arg.substringBefore('/').trim().equals("Android", ignoreCase = true)) return false
        if ('/' !in arg && !arg.startsWith(".")) return true
        if ("/dev/" in arg || arg.endsWith("/dev")) return false
        return arg.split('/').none { it.startsWith(".") || it.startsWith("~") }
    }

    private val SORT_FLAGS_RE = Regex("^-[bdfghiMnRrsuVcz]+$")
    private val SORT_KEY_RE = Regex("^-k[0-9.,bdfghiMnRrV]*$")
    private val SORT_SEP_RE = Regex("^-t.?$")
    private val UNIQ_FLAGS_RE = Regex("^-[cdiuDz]+$")
    private val UNIQ_FIELD_RE = Regex("^-[cdiuDz]*[fsw][0-9]+$")
    private val UNIQ_FIELD_FLAG_RE = Regex("^-[cdiuDz]*[fsw]$")
    private val DIGITS_RE = Regex("^[0-9]+$")

    /** `sort -o FILE` / `-T DIR` and `uniq IN OUT` write files: only known read-only flags pass. */
    private fun argsAreReadOnly(cmd: SimpleCommand): Boolean = when (cmd.program) {
        "sort" -> cmd.args.all {
            !it.startsWith("-") || SORT_FLAGS_RE.matches(it) || SORT_KEY_RE.matches(it) || SORT_SEP_RE.matches(it)
        }
        "uniq" -> {
            // No operands at all (a second one is the output file): flags and their numeric values only.
            var i = 0
            var ok = true
            while (ok && i < cmd.args.size) {
                val a = cmd.args[i]
                when {
                    UNIQ_FLAGS_RE.matches(a) || UNIQ_FIELD_RE.matches(a) -> i++
                    UNIQ_FIELD_FLAG_RE.matches(a) && i + 1 < cmd.args.size && DIGITS_RE.matches(cmd.args[i + 1]) -> i += 2
                    else -> ok = false
                }
            }
            ok
        }
        else -> true
    }

    /**
     * Splits on unquoted `|`; quoted spans end at the next matching quote (anything the simple-command
     * parser would read differently is rejected there). Null for an unterminated quote.
     */
    private fun splitPipeline(command: String): List<String>? {
        val parts = mutableListOf<String>()
        var start = 0
        var i = 0
        while (i < command.length) {
            val c = command[i]
            if (c == '\'' || c == '"') {
                val close = command.indexOf(c, i + 1)
                if (close == -1) return null
                i = close + 1
                continue
            }
            if (c == '|') {
                parts += command.substring(start, i)
                start = i + 1
            }
            i++
        }
        parts += command.substring(start)
        return parts
    }

    // ---- File reads in shared storage ----

    private const val TOOL_KEY_PREFIX = "tool:"
    private const val PROG_KEY_PREFIX = "prog:"
    private const val SHARED_KEY_SUFFIX = "@shared"
    private val SHARED_ROOTS = listOf("/sdcard", "/storage/emulated/0")

    private enum class ArgType { PATH, LINE, BYTE_OFFSET, MAX_LINES, QUERY }

    /**
     * Exact argument schema of one file tool, from agy 1.5.30's real permission requests (see
     * AgyRealShapeTest / FewerPromptsPolicyTest) and the relay's MCP_TOOLS. [required] keys must be present.
     */
    private data class FileToolSchema(val viaRelay: Boolean, val args: Map<String, ArgType>, val required: Set<String>)

    private val FILE_TOOL_SCHEMAS = mapOf(
        // agy native: {"Path", "StartLine", "EndLine"} or {"Path", "ByteOffset"}.
        "read_file" to FileToolSchema(
            viaRelay = false,
            args = mapOf(
                "Path" to ArgType.PATH,
                "StartLine" to ArgType.LINE,
                "EndLine" to ArgType.LINE,
                "ByteOffset" to ArgType.BYTE_OFFSET,
            ),
            required = setOf("Path"),
        ),
        // Relay: without a path find_files searches the relay's cwd (Termux home), so it is required.
        "find_files" to FileToolSchema(
            viaRelay = true,
            args = mapOf("path" to ArgType.PATH, "query" to ArgType.QUERY),
            required = setOf("path", "query"),
        ),
        "read_file_text" to FileToolSchema(
            viaRelay = true,
            args = mapOf("path" to ArgType.PATH, "max_lines" to ArgType.MAX_LINES),
            required = setOf("path"),
        ),
    )

    /** File tools that never offer a plain "Always allow"; the ones without a schema always ask. */
    private val FILE_TOOL_NAMES = setOf("read_file", "list_dir", "find_by_name", "grep_search", "find_files", "read_file_text")

    /** agy's exact `call_mcp_tool` envelope. */
    private val WRAPPER_KEYS = setOf("Arguments", "ServerName", "ToolName")

    /**
     * Decision for a file tool in agy's exact shape (null: not one, so the generic rules apply).
     * Shared-storage reads offer `tool:<name>@shared`; anything off-schema asks without "Always allow".
     */
    private fun decideFileTool(req: AcpEvent.PermissionRequest, allowList: Set<String>): PolicyDecision? {
        val call = req.toolCall
        val raw = call.rawInput as? JsonObject ?: return null
        val name: String
        val args: JsonObject
        if (isMcpWrapper(req)) {
            name = (raw["ToolName"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
            if (name !in FILE_TOOL_NAMES) return null
            if (raw.keys != WRAPPER_KEYS) return null
            val server = raw["ServerName"] as? JsonPrimitive ?: return null
            if (!server.isString || server.content != RELAY_SERVER) return null
            args = raw["Arguments"] as? JsonObject ?: return PolicyDecision.Ask(null)
        } else {
            name = call.name ?: return null
            if (name !in FILE_TOOL_NAMES || call.kind != "read") return null
            args = raw
        }
        val schema = FILE_TOOL_SCHEMAS[name] ?: return PolicyDecision.Ask(null)
        if (schema.viaRelay != isMcpWrapper(req)) return PolicyDecision.Ask(null)
        // agy sends the input twice (`args`, `rawInput`); both must say the same thing.
        if (call.args != null && call.args != raw) return PolicyDecision.Ask(null)
        if (!argsMatch(schema, args)) return PolicyDecision.Ask(null)

        val key = "$TOOL_KEY_PREFIX$name$SHARED_KEY_SUFFIX"
        if (key in allowList) {
            allowOnceOptionId(req.options)?.let { return PolicyDecision.AutoAllow(it) }
        }
        return PolicyDecision.Ask(key)
    }

    private fun argsMatch(schema: FileToolSchema, args: JsonObject): Boolean {
        if (!args.keys.containsAll(schema.required)) return false
        return args.all { (k, v) ->
            val type = schema.args[k] ?: return false
            val p = v as? JsonPrimitive ?: return false
            when (type) {
                ArgType.PATH -> p.isString && isSharedStoragePath(p.content)
                ArgType.LINE -> intIn(p, 1L..10_000_000L)
                ArgType.BYTE_OFFSET -> intIn(p, 0L..Int.MAX_VALUE.toLong())
                ArgType.MAX_LINES -> intIn(p, 1L..100_000L)
                ArgType.QUERY -> p.isString && isPlainQuery(p.content)
            }
        }
    }

    /** A bare JSON integer (not a string, float, exponent or literal) within [range]. */
    private fun intIn(p: JsonPrimitive, range: LongRange): Boolean {
        if (p.isString || !DIGITS_RE.matches(p.content) || p.content.length > 12) return false
        return p.content.toLong() in range
    }

    /**
     * An absolute path at or under a shared-storage root: no `%` `\` `~`, controls, globs, empty or
     * dot-prefixed segments (so no `..`), no edge whitespace in a segment, no `Android/` app data, and
     * nothing that NFKC would turn into something else (fullwidth dots and slashes).
     */
    private fun isSharedStoragePath(path: String): Boolean {
        for (c in path) {
            if (c in "%\\~*?[]{}") return false
            if (c.isISOControl()) return false
            when (Character.getType(c).toByte()) {
                Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                Character.PRIVATE_USE, Character.UNASSIGNED,
                -> return false
            }
        }
        if (!Normalizer.isNormalized(path, Normalizer.Form.NFKC)) return false
        val root = SHARED_ROOTS.firstOrNull { path == it || path == "$it/" || path.startsWith("$it/") } ?: return false
        val rest = path.removePrefix(root).removePrefix("/")
        if (rest.isEmpty()) return true
        val segments = rest.split('/')
        if (segments.first().equals("Android", ignoreCase = true)) return false
        return segments.all { seg ->
            seg.isNotEmpty() &&
                !seg.startsWith(".") &&
                !seg.first().isWhitespace() && !seg.last().isWhitespace() &&
                !Character.isSpaceChar(seg.first()) && !Character.isSpaceChar(seg.last())
        }
    }

    /** find_files' substring: letters, digits, space and `._-+,@`, not starting with `.`/`-`, no `..`. */
    private fun isPlainQuery(q: String): Boolean {
        if (q.isEmpty() || q.length > 128 || q.isBlank()) return false
        if (q.startsWith(".") || q.startsWith("-") || q.startsWith(" ") || q.endsWith(" ") || ".." in q) return false
        if (!Normalizer.isNormalized(q, Normalizer.Form.NFKC)) return false
        return q.all { it.isLetterOrDigit() || it in " ._-+,@" }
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
}
