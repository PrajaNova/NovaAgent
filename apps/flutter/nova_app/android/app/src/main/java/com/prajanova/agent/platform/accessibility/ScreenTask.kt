package com.prajanova.agent.platform.accessibility

import com.prajanova.agent.core.ParamSpec
import com.prajanova.agent.core.ParamType
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolRegistry
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.capLines
import com.prajanova.agent.core.sanitizeMarkup
import uniffi.nova_ffi.TapRisk
import com.prajanova.agent.core.ToolSpec
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.enumP
import com.prajanova.agent.host.phone.findApp
import com.prajanova.agent.host.phone.str
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.estimatedPromptTokens
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.ToolWire

/**
 * Carries out one approved task inside one app (the `use_app` tool, after its card). Each step sends the model a
 * fresh short prompt: the task, what was done, the current screen; it answers with one action. Code does the rest:
 * runs it, rereads the screen, decides whether it worked, and writes the list of steps in the reply.
 *
 * Only the approved app is touched. Taps that could send, pay, delete or the like ([needsApproval]) go back to the
 * user first; passwords and codes end the task. Cancelling the caller (Stop) ends it between steps.
 */
class ScreenTask(
    private val generate: (LlmRequest) -> Flow<String>,
    private val screen: ScreenControl,
    private val apps: () -> List<AppEntry>,
    private val launch: (AppEntry) -> Unit,
    private val options: suspend () -> LlmOptions,
    private val trace: (String) -> Unit = {},
    /** The screen-control bar and hand-back card over the app; without one a password or code ends the task. */
    private val progress: ScreenTaskProgress = NoScreenTaskProgress,
) {
    /**
     * True when the last [run] finished its goal.
     * ponytail: one field, not a result type, because only one screen task can drive the screen at a time.
     */
    @Volatile var lastOk: Boolean = false
        private set

    /**
     * [app] is already opening (or already in front). [approve] shows a tap-only card in NovaAgent. [allowed] is asked
     * first with the app's label and the button's words: true (a saved ✓✓ always allow, untainted turn) taps
     * without the card. [approveTap] shows the card with the same app and button (for ✓✓). Returns the reply for the user.
     */
    suspend fun run(
        app: String,
        goal: String,
        status: suspend (String) -> Unit,
        approve: suspend (String) -> Boolean,
        allowed: suspend (app: String, button: String) -> Boolean = { _, _ -> false },
        approveTap: suspend (card: String, app: String, button: String) -> Boolean = { card, _, _ -> approve(card) },
    ): String {
        lastOk = false
        val target = findApp(app, apps()) ?: return "No app called $app"
        val inPlace = screen.frontPackage() == target.packageName
        return run(target, goal, status, approve, inPlace = inPlace, allowed = allowed, approveTap = approveTap)
    }

    /** Runs in [target], either freshly opened (`inPlace = false`) or already in front (`inPlace = true`). */
    suspend fun run(
        target: AppEntry,
        goal: String,
        status: suspend (String) -> Unit,
        approve: suspend (String) -> Boolean,
        inPlace: Boolean = true,
        allowed: suspend (app: String, button: String) -> Boolean = { _, _ -> false },
        approveTap: suspend (card: String, app: String, button: String) -> Boolean = { card, _, _ -> approve(card) },
    ): String {
        lastOk = false
        val done = ArrayList<String>()
        progress.started(target.label)
        _live.value = Live(app = target.label, goal = goal, step = 0, label = "Looking at ${target.label}")
        val result = try {
            steps(target, goal, done, { text ->
                _live.value = _live.value?.let { it.copy(step = it.step + 1, label = text, waitingForYou = false) }
                status(text)
            }, inPlace, allowed, { card, tapApp, button ->
                _live.value = _live.value?.copy(waitingForYou = true)
                try {
                    approveTap(card, tapApp, button)
                } finally {
                    _live.value = _live.value?.copy(waitingForYou = false)
                }
            })
        } catch (e: LlmError) {
            trace("task error=${e.message}")
            val msg = when (e) {
                is LlmError.NotDownloaded -> PhoneBrain.DOWNLOAD_MESSAGE
                is LlmError.NotEnoughMemory -> e.message ?: PhoneBrain.OUT_OF_MEMORY
                is LlmError.OutOfMemory -> PhoneBrain.OUT_OF_MEMORY
                is LlmError.LoadFailed -> PhoneBrain.LOAD_FAILED
                else -> "The phone brain stopped, so I didn't finish."
            }
            End(msg)
        } finally {
            progress.ended()
            _live.value = null
        }
        lastOk = result.ok
        // NovaAgent is the home screen: Home shows the answer. Someone who left the app themselves isn't pulled back.
        if (!inPlace && result.goHome) screen.press("home")
        val steps = if (done.isEmpty()) "I didn't change anything in ${target.label}." else "Steps in ${target.label}: ${done.joinToString(", ")}."
        return "${result.text}\n$steps"
    }

    private class End(val text: String, val goHome: Boolean = true, val ok: Boolean = false)

    private suspend fun steps(
        target: AppEntry,
        goal: String,
        done: MutableList<String>,
        status: suspend (String) -> Unit,
        inPlace: Boolean,
        allowed: suspend (app: String, button: String) -> Boolean,
        approveTap: suspend (card: String, app: String, button: String) -> Boolean,
    ): End {
        var reading = if (inPlace) screen.read(MAX_LINES) else waitFor(target)
        var note = if (inPlace) "${target.label} is open." else "${target.label} was just opened."
        var still = 0
        var lastFailed = false
        var scrollEnded = false
        val typed = ArrayList<String>()
        repeat(MAX_STEPS) { step ->
            val now = reading as? ScreenReading.Outline ?: return blocked(target, reading)
            if (now.pkg != target.packageName) return left(target)
            val handBack = handBackReason(now)
            if (handBack != null) {
                if (progress === NoScreenTaskProgress) return End(secretEnd(target))
                trace("task step=${step + 1} hand_back=$handBack")
                if (!progress.handBack(handBack, HAND_BACK_TIMEOUT_MS)) {
                    return End("You took over in ${target.label}, so I stopped.", goHome = false)
                }
                reading = screen.read(MAX_LINES)
                note = "The user did a step on this screen themselves (password, code or card). Go on with the task."
                return@repeat
            }

            trace("task step=${step + 1} screen=${now.text.take(1_500).replace("\n", " | ")}")
            val call = ask(target, goal, done, note, now, canScroll = !scrollEnded)
            trace("task step=${step + 1} call=${call?.tool} id=${call?.args?.get("id")}")
            // The model took a while: act only on what is on the screen now.
            val fresh = screen.read(MAX_LINES)
            val inFront = fresh is ScreenReading.Outline && fresh.pkg == target.packageName
            val invalid = if (call == null) "Call exactly one tool." else REGISTRY.validate(call)
            if (call == null || invalid != null) {
                note = "Error: $invalid"
                lastFailed = true
                if (++still == MAX_STILL) return End(STUCK)
                return@repeat
            }
            if (call.tool == "screen_tap" && now.lines.find { it.id == call.args["id"]?.toInt() }?.tappable != true) {
                note = "Error: item ${call.args["id"]} can't be tapped. Pick a BTN or CARD, or scroll up or down to find it."
                lastFailed = true
                if (++still == MAX_STILL) return End(STUCK)
                return@repeat
            }
            if (call.tool == "finish") {
                val answer = call.args["answer"].orEmpty().trim()
                val finished = call.args["done"].equals("yes", ignoreCase = true) && !lastFailed
                return End(
                    goHome = inFront,
                    ok = finished,
                    text = when {
                        !call.args["done"].equals("yes", ignoreCase = true) -> "I couldn't finish. $answer"
                        lastFailed -> "I'm not sure this worked, because the last step failed. $answer"
                        done.none { it.startsWith("tapped") || it.startsWith("typed") } -> "From ${target.label}'s screen: $answer"
                        else -> answer
                    },
                )
            }

            if (fresh !is ScreenReading.Outline) return blocked(target, fresh)
            if (!inFront) return left(target)
            var line = call.args["id"]?.toInt()?.let { id -> now.lines.find { it.id == id } }
            if (asksForSecret(fresh) || (line != null && sameItem(line, fresh) == null)) {
                reading = fresh
                note = "The screen changed before you acted. Look again."
                return@repeat
            }
            line = line?.let { sameItem(it, fresh) }
            progress.step(
                step + 1,
                when (call.tool) {
                    "screen_tap" -> "Tapping ${line?.let(::nameOf) ?: "an item"}…"
                    "screen_type" -> "Typing \u201c${call.args["text"].orEmpty().take(ScreenReader.MAX_SHOWN)}\u201d…"
                    "screen_scroll" -> if (call.args["direction"].equals("down", ignoreCase = true)) "Scrolling down…" else "Scrolling up…"
                    else -> "Going back…"
                },
            )
            var before: ScreenReading.Outline = fresh
            val what: String
            val ok: Boolean
            when (call.tool) {
                "screen_tap" -> {
                    what = "tapped ${line?.let(::nameOf)}"
                    // A nameless button is never always-allowed: there is nothing to save it by.
                    if (line != null && needsApproval(line) &&
                        !(line.name.isNotEmpty() && allowed(target.label, line.name.take(ScreenReader.MAX_SHOWN)))
                    ) {
                        val card = "In ${target.label}: tap ${nameOf(line)}" +
                            if (typed.isEmpty()) "" else typed.joinToString(prefix = " (after typing ", postfix = ")") { "\"$it\"" }
                        if (!inPlace) screen.press("home") // the card is in NovaAgent
                        if (!approveTap(card, target.label, line.name.take(ScreenReader.MAX_SHOWN))) return End("You didn't approve \"tap ${nameOf(line)}\", so I stopped.", goHome = false)
                        if (inPlace) {
                            before = screen.read(MAX_LINES) as? ScreenReading.Outline ?: return End(CHANGED)
                            if (before.pkg != target.packageName || !sameEditables(fresh, before)) return End(CHANGED)
                        } else {
                            launch(target)
                            before = waitFor(target) as? ScreenReading.Outline ?: return End(CHANGED)
                            if (before.pkg != target.packageName) return left(target)
                            // Same words on another page could be another chat or file, so the whole screen must match.
                            if (before.text != fresh.text) return End(CHANGED)
                        }
                        line = sameItem(line, before) ?: return End(CHANGED)
                    }
                    ok = line != null && screen.tap(line.id)
                }
                "screen_type" -> {
                    val text = call.args.getValue("text")
                    what = "typed \"$text\""
                    ok = line != null && line.node.editable && screen.type(line.id, text)
                    if (ok) typed += text
                }
                "screen_scroll" -> {
                    val down = call.args["direction"].equals("down", ignoreCase = true)
                    what = "scrolled ${if (down) "down" else "up"}"
                    ok = screen.scroll(down)
                }
                else -> {
                    what = "went back"
                    ok = screen.press("back")
                }
            }
            status("${target.label}: $what")
            reading = settle(before.text)
            val changed = (reading as? ScreenReading.Outline)?.text != before.text
            val scroll = call.tool == "screen_scroll"
            scrollEnded = scroll && !(ok && changed)
            if (!scroll) lastFailed = !(ok && changed)
            when {
                ok && changed -> {
                    done += what
                    still = 0
                    note = "You $what. The screen changed."
                    if (call.tool == "screen_tap" && done.size >= MAX_SAME && done.takeLast(MAX_SAME).all { it == what }) return End(REPEATED)
                }
                else -> {
                    // It may still have done something (a slow send), so the reply lists it.
                    if (ok && !scroll) done += "$what (no visible change)"
                    note = if (scroll) "That is the end of the list: the last item listed below is the last one." else "You tried \"$what\" but nothing visible changed. Don't repeat it."
                    if (++still == MAX_STILL) return End(STUCK)
                }
            }
            trace("task step=${step + 1} ok=$ok changed=$changed")
        }
        return End("I stopped after $MAX_STEPS steps without finishing.")
    }

    private fun blocked(target: AppEntry, r: ScreenReading) =
        if (r is ScreenReading.Denied) End("A private or system screen came up in ${target.label}. That part is yours.", goHome = false)
        else End("I couldn't read ${target.label}'s screen.")

    private fun left(target: AppEntry) = End("${target.label} is no longer in front, so I stopped.", goHome = false)

    /** The model's one action, or null when it didn't write a readable call. */
    private suspend fun ask(
        target: AppEntry, goal: String, done: List<String>, note: String, now: ScreenReading.Outline, canScroll: Boolean,
    ): ToolCall? {
        // The innermost scroll area is the content; an outer one often only hides the header.
        val list = now.scroll ?: now.lines.lastOrNull { it.node.scrollable }?.node
        val ways = listOfNotNull("up".takeIf { list?.moreAbove != false }, "down".takeIf { list?.moreBelow != false })
        val more = (if (list?.moreAbove == true) "More items above: scroll up to see them.\n" else "") +
            if (list?.moreBelow == true) "More items below: scroll down to see them.\n" else ""
        val tools = SPECS.mapNotNull { spec ->
            if (spec.name != "screen_scroll") spec
            else if (!canScroll || ways.isEmpty()) null
            else spec.copy(params = listOf(enumP("direction", ways.joinToString(" or "), ways)))
        }
        fun request(outline: String) = LlmRequest(
            system = CoreHolder.promptsScreenTaskSystem(),
            user = CoreHolder.promptsScreenTaskUser(
                app = target.label,
                task = sanitizeMarkup(goal),
                alreadyDone = done.takeLast(MAX_SHOWN_STEPS).joinToString(", ").ifEmpty { "nothing" }.let(::sanitizeMarkup),
                note = sanitizeMarkup(note),
                outline = outline,
                more = more,
            ),
            maxTokens = REPLY_TOKENS,
            temperature = 0.0, // not the chat setting: a tap should be the likeliest choice
            // No thinking either: tried with 256 tokens on 2026-12-16, 10 s more per step and no better taps.
            tools = tools,
        )
        val free = options().contextTokens - REPLY_TOKENS - request("").estimatedPromptTokens()
        val outline = capLines(now.text, (free * 5 / 2).coerceIn(MIN_SCREEN_CHARS, MAX_SCREEN_CHARS))
        val think = ToolWire.thinkFilter()
        val calls = ToolWire.callFilter()
        try {
            generate(request(outline)).collect { calls.feed(think.feed(it)) }
        } catch (_: LlmError.ToolCallParse) {
            return null
        }
        calls.feed(think.flush())
        calls.flush()
        return calls.call?.let(ToolWire::parseCall)
    }

    /** Waits for [target] to be in front with a steady screen; returns the last reading either way. */
    private suspend fun waitFor(target: AppEntry): ScreenReading {
        var last: ScreenReading = ScreenReading.Empty
        repeat(OPEN_POLLS) {
            delay(POLL_MS)
            val r = screen.read(MAX_LINES)
            if (r is ScreenReading.Outline && r.pkg == target.packageName && r.text == (last as? ScreenReading.Outline)?.text) return r
            last = r
        }
        return last
    }

    /** The screen after an action: as soon as it differs from [before] and holds still, else the last reading. */
    private suspend fun settle(before: String): ScreenReading {
        var last: ScreenReading = ScreenReading.Empty
        repeat(SETTLE_POLLS) {
            delay(POLL_MS)
            val r = screen.read(MAX_LINES)
            val text = (r as? ScreenReading.Outline)?.text
            if (text != null && text != before && text == (last as? ScreenReading.Outline)?.text) return r
            last = r
        }
        return last
    }

    /**
     * The screen task running now, for `screen.state`: the app, the goal, how many steps it has taken, the last thing
     * it did, and whether it waits for the user's tap on a card in NovaAgent. Null when none runs.
     * ponytail: global, because only one screen task can drive the screen at a time.
     */
    data class Live(val app: String, val goal: String, val step: Int, val label: String, val waitingForYou: Boolean = false)

    companion object {
        private val _live = kotlinx.coroutines.flow.MutableStateFlow<Live?>(null)
        val live: kotlinx.coroutines.flow.StateFlow<Live?> = _live

        const val MAX_STEPS = 15
        const val MAX_STILL = 3
        // ponytail: also ends a task that really needs the same button more than 3 times in a row.
        const val MAX_SAME = 3
        const val REPEATED = "I kept repeating the same tap, so I stopped."
        const val STUCK = "I got stuck: the last $MAX_STILL tries changed nothing I could see."
        /** How long a hand-back waits for Continue before the task ends. */
        const val HAND_BACK_TIMEOUT_MS = 5 * 60_000L
        const val CHANGED = "The screen changed while I waited for you, so I stopped without tapping."
        private const val MAX_LINES = 80
        private const val MAX_SHOWN_STEPS = 6
        private const val REPLY_TOKENS = 128
        private const val MIN_SCREEN_CHARS = 300
        private const val MAX_SCREEN_CHARS = 3_000
        private const val POLL_MS = 400L
        private const val OPEN_POLLS = 20
        private const val SETTLE_POLLS = 6

        private val ID = ParamSpec("id", ParamType.INT, "Item number on the current screen")
        val SPECS = listOf(
            ToolSpec("screen_tap", "Tap an item.", listOf(ID)),
            ToolSpec("screen_type", "Type text into an input.", listOf(ID, str("text", "What to type"))),
            ToolSpec("screen_scroll", "Scroll to see more.", listOf(enumP("direction", "down or up", listOf("down", "up")))),
            ToolSpec("screen_back", "Press Back.", emptyList()),
            ToolSpec(
                "finish", "End the task.",
                listOf(enumP("done", "Was the task done?", listOf("yes", "no")), str("answer", "One short sentence for the user")),
            ),
        )
        private val REGISTRY = ToolRegistry(SPECS)

        private val SECRET = Regex(
            "\\b(otp|one[- ]time|verification code|security code|cvv|cvc|card number|pin|passcode|password)\\b", RegexOption.IGNORE_CASE,
        )

        /** True when a tap must be approved: a risky word, no words at all, or words the list can't judge. */
        internal fun needsApproval(line: OutlineLine): Boolean =
            line.name.isEmpty() || line.tapText.isBlank() || CoreHolder.tapRisk(line.tapText) == TapRisk.RISKY

        private val ASKS_FOR_CODE = Regex(
            "\\b(otp|one[- ]time (code|password|pin)|verification code|digit (code|pin)|cvv|cvc|(enter|type)\\b.{0,30}\\b(code|pin|passcode|password))\\b",
            RegexOption.IGNORE_CASE,
        )

        /** A password field, an input named or hinted as a secret, or any input on a page that asks for a code. */
        internal fun asksForSecret(r: ScreenReading.Outline) = r.lines.any { l ->
            l.node.password || (l.node.editable && SECRET.containsMatchIn("${l.name} ${l.node.hint.orEmpty()}"))
        } || (r.lines.any { it.node.editable } && r.lines.any { ASKS_FOR_CODE.containsMatchIn(it.label) })

        private fun secretEnd(target: AppEntry) =
            "${target.label} needs your password or code. Open it, enter that yourself, then ask me again."

        private val CARD = Regex("\\b(cvv|cvc|card number|expiry|expiration)\\b", RegexOption.IGNORE_CASE)

        /**
         * The step this screen hands back to the user, or null: [asksForSecret] screens only, as a password (sign in),
         * card details (payment) or a code. Pausing never runs an action, so this rule stays here, not in nova-policy;
         * risky taps (pay, send) still go through `CoreHolder.tapRisk`.
         */
        internal fun handBackReason(r: ScreenReading.Outline): HandBack? {
            if (!asksForSecret(r)) return null
            val inputs = r.lines.filter { it.node.editable || it.node.password }
            return when {
                inputs.any { CARD.containsMatchIn("${it.name} ${it.node.hint.orEmpty()}") } -> HandBack.Payment
                inputs.any { it.node.password && !ASKS_FOR_CODE.containsMatchIn("${it.name} ${it.node.hint.orEmpty()}") } &&
                    r.lines.none { ASKS_FOR_CODE.containsMatchIn(it.label) } -> HandBack.SignIn
                else -> HandBack.Code
            }
        }

        private fun nameOf(line: OutlineLine) =
            if (line.name.isEmpty()) "a button with no label (item ${line.id})" else "\"${line.name.take(ScreenReader.MAX_SHOWN)}\""

        /** [old] on the screen [now]: the same number with exactly the same words, else null. */
        internal fun sameItem(old: OutlineLine, now: ScreenReading.Outline): OutlineLine? = now.lines.find { it.id == old.id }?.takeIf {
            it.name == old.name && it.tapText == old.tapText && it.node.clickable == old.node.clickable && it.node.editable == old.node.editable
        }

        /** True when all editable fields keep the exact same labels. */
        internal fun sameEditables(old: ScreenReading.Outline, now: ScreenReading.Outline): Boolean =
            old.lines.filter { it.node.editable }.map { it.label } == now.lines.filter { it.node.editable }.map { it.label }
    }
}
