package com.prajanova.agent.platform.bubble

import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.AgentOutcome
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenOutline
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.host.phone.findApp
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.apps.AppEntry
import java.time.LocalDateTime
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.TurnSource

/**
 * Runs one spoken command for the bubble: instant local [ScreenCommands] first (find, type, tap, scroll),
 * risky taps only after [awaitApproval], the shared [TurnEngine] (`fromVoice = true`) when a skill matches,
 * and [ScreenTask] (`inPlace = true`) for anything else.
 */
internal class ScreenCommandRunner(
    private val screen: ScreenControl,
    private val apps: () -> List<AppEntry>,
    private val launch: (AppEntry) -> Unit,
    private val screenTask: ScreenTask,
    private val engine: TurnEngine,
    private val tools: StepExecutor,
    private val compute: CoroutineDispatcher,
    private val trace: (String) -> Unit,
    private val outlines: MutableStateFlow<List<Outline>>,
    private val say: (Long, String) -> Unit,
    private val showOutcome: (BubbleLook) -> Unit,
    private val closeChannel: (Long) -> Unit,
    private val awaitApproval: suspend (Long, String) -> Boolean,
    private val clock: () -> LocalDateTime = LocalDateTime::now,
    private val requiresConfirm: (String) -> Boolean = { CoreHolder.requiresConfirm(it, source = TurnSource.BUBBLE) },
    private val matchesSkill: (String) -> Boolean = { false },
) {
    private enum class TapResult { Tapped, Cancelled, Changed, Failed }

    private sealed interface PollResult {
        data class Found(val line: OutlineLine) : PollResult
        data class Blocked(val message: String) : PollResult
        data object TimedOut : PollResult
    }

    /** The matches offered after "Which one?", waiting for "the second one". */
    @Volatile var pendingChoices: List<OutlineLine>? = null

    suspend fun execute(turnId: Long, said: String, choices: List<OutlineLine>?) {
        val pickedIndex = choices?.let { ScreenCommands.ordinal(said, it.size) }
        val pickedChoice = if (pickedIndex != null && choices != null) choices[pickedIndex] else null
        val cmd = if (pickedChoice != null) null else ScreenCommands.parse(said)
        val cmdName = when {
            pickedChoice != null -> "Ordinal"
            cmd != null -> cmd.javaClass.simpleName
            matchesSkill(said) -> "Turn"
            else -> "Gemma"
        }

        // Before reading: leaving must work on screens that can't be read.
        if (cmd is ScreenCommand.Back || cmd is ScreenCommand.Home) {
            val ok = withContext(compute) { screen.press(if (cmd is ScreenCommand.Home) "home" else "back") }
            trace("cmd=$cmdName result=$ok")
            if (ok) succeed(turnId) else fail(turnId, FAILED_SPEECH)
            return
        }

        // Anything code can't parse may be a calculator sum on screen; a skill match goes to the shared turn loop.
        if (pickedChoice == null && cmd == null) {
            val reading = withContext(compute) { screen.read(MAX_LINES) } as? ScreenReading.Outline
            if (reading != null && !ScreenTask.asksForSecret(reading)) {
                ScreenCommands.sumKeys(said, reading.lines)?.takeIf { keys -> keys.none(ScreenTask::needsApproval) }?.let { keys ->
                    pressSum(turnId, keys)
                    return
                }
            }
            if (matchesSkill(said)) {
                runTurn(turnId, said)
                return
            }
        }

        val reading = readOutline(turnId, cmdName) ?: return

        if (pickedChoice != null) {
            val freshLine = ScreenTask.sameItem(pickedChoice, reading)
            if (freshLine == null) {
                trace("cmd=Ordinal result=changed")
                fail(turnId, SCREEN_CHANGED_SPEECH)
            } else {
                val res = tapWithGate(turnId, freshLine, reading)
                trace("cmd=Ordinal result=$res")
                finishTap(turnId, res)
            }
            return
        }

        when (cmd) {
            is ScreenCommand.Scroll -> {
                val ok = withContext(compute) { screen.scroll(cmd.down) }
                trace("cmd=Scroll result=${if (ok) "ok" else "end"}")
                if (ok) succeed(turnId) else fail(turnId, END_OF_LIST_SPEECH)
            }
            is ScreenCommand.Tap -> {
                val matched = ScreenCommands.matches(cmd.label, reading.lines)
                when {
                    matched.isEmpty() -> {
                        // Not Gemma: when nothing matches it taps something else ("subscribe" opened a menu).
                        trace("cmd=Tap result=none")
                        fail(turnId, "I can't find ${cmd.label} on this screen.")
                    }
                    matched.size == 1 -> {
                        val res = tapWithGate(turnId, matched.single(), reading)
                        trace("cmd=Tap result=$res")
                        finishTap(turnId, res)
                    }
                    else -> {
                        promptChoices(turnId, matched)
                        trace("cmd=Tap result=choices(${pendingChoices?.size ?: 0})")
                    }
                }
            }
            is ScreenCommand.Type -> {
                val editables = reading.lines.filter { it.node.editable && !it.node.password }
                val target = editables.firstOrNull { it.node.focused } ?: editables.singleOrNull()
                if (target == null) {
                    trace("cmd=Type result=no_box")
                    fail(turnId, TAP_BOX_SPEECH)
                } else {
                    val ok = withContext(compute) { screen.type(target.id, cmd.text) }
                    trace("cmd=Type result=$ok")
                    if (ok) succeed(turnId) else fail(turnId, FAILED_SPEECH)
                }
            }
            is ScreenCommand.Search -> handleSearch(turnId, cmd, reading)
            is ScreenCommand.Open -> handleOpen(turnId, cmd, reading)
            is ScreenCommand.Nth -> {
                val rows = withContext(compute) { ScreenCommands.rows(reading.lines, screen::bounds) }
                val row = if (cmd.index == -1) rows.lastOrNull() else rows.getOrNull(cmd.index)
                if (row == null) {
                    trace("cmd=Nth result=only(${rows.size})")
                    fail(turnId, "I can't find that one on this screen.")
                } else {
                    val res = tapWithGate(turnId, row, reading)
                    trace("cmd=Nth result=$res")
                    finishTap(turnId, res)
                }
            }
            ScreenCommand.Back, ScreenCommand.Home -> Unit // handled above
            null -> {
                trace("cmd=Gemma result=start")
                runGemma(turnId, said, reading)
            }
        }
    }

    /** Presses a sum on the keypad in front and says the number its display then shows. */
    private suspend fun pressSum(turnId: Long, keys: List<OutlineLine>) {
        for (key in keys) {
            if (!withContext(compute) { screen.tap(key.id) }) {
                trace("cmd=Sum result=failed")
                return fail(turnId, FAILED_SPEECH)
            }
            delay(KEY_MS)
        }
        delay(SUM_SETTLE_MS)
        val shown = withContext(compute) { screen.read(MAX_LINES) } as? ScreenReading.Outline
        val answer = shown?.lines?.firstOrNull { it.node.editable }?.label?.let { spokenNumber(it) }
        trace("cmd=Sum result=${if (answer == null) "no_display" else "ok"}")
        if (answer == null) return fail(turnId, NO_ANSWER_SPEECH)
        showOutcome(BubbleLook.Done)
        say(turnId, answer)
    }

    private suspend fun readOutline(turnId: Long, cmdName: String): ScreenReading.Outline? {
        val reading = withContext(compute) { screen.read(MAX_LINES) }
        return when (reading) {
            is ScreenReading.Denied -> {
                trace("cmd=$cmdName result=denied")
                fail(turnId, PRIVATE_SCREEN_SPEECH)
                null
            }
            ScreenReading.Empty -> {
                trace("cmd=$cmdName result=empty")
                fail(turnId, EMPTY_SCREEN_SPEECH)
                null
            }
            is ScreenReading.Outline -> {
                if (ScreenTask.asksForSecret(reading)) {
                    trace("cmd=$cmdName result=secret")
                    fail(turnId, SECRET_SPEECH)
                    null
                } else {
                    reading
                }
            }
        }
    }

    private suspend fun handleSearch(
        turnId: Long,
        cmd: ScreenCommand.Search,
        reading: ScreenReading.Outline,
    ) {
        val editables = reading.lines.filter { it.node.editable && !it.node.password }
        val directBox = editables.firstOrNull { it.node.focused && isSearchNamed(it) }
            ?: editables.firstOrNull { isSearchNamed(it) }
        if (directBox != null) {
            val ok = withContext(compute) { screen.type(directBox.id, cmd.query) && screen.submit(directBox.id) }
            trace("cmd=Search result=direct($ok)")
            if (ok) succeed(turnId) else fail(turnId, FAILED_SPEECH)
            return
        }
        // The shortest label is the plain "Search"; longer ones are often "Recent searches".
        val searchBtn = reading.lines.filter { it.tappable && !it.covered }
            .filter { line -> line.name.ifEmpty { line.tapText }.let { it.contains("search", true) && !it.contains("voice", true) } }
            .minByOrNull { it.name.ifEmpty { it.tapText }.length }
            ?: beforeClear(reading)
        if (searchBtn == null) {
            // Not Gemma: with no search box in its list it taps something else and says it worked.
            trace("cmd=Search result=none")
            fail(turnId, NO_SEARCH_SPEECH)
            return
        }
        val tapRes = tapWithGate(turnId, searchBtn, reading)
        if (tapRes != TapResult.Tapped) {
            trace("cmd=Search result=btn_$tapRes")
            finishTap(turnId, tapRes)
            return
        }
        when (val poll = pollForSearchBox(hadOtherBoxes = editables.isNotEmpty())) {
            is PollResult.Found -> {
                val ok = withContext(compute) { screen.type(poll.line.id, cmd.query) && screen.submit(poll.line.id) }
                trace("cmd=Search result=polled($ok)")
                if (ok) succeed(turnId) else fail(turnId, FAILED_SPEECH)
            }
            is PollResult.Blocked -> {
                trace("cmd=Search result=blocked")
                fail(turnId, poll.message)
            }
            PollResult.TimedOut -> {
                trace("cmd=Search result=poll_timeout")
                fail(turnId, FAILED_SPEECH)
            }
        }
    }

    private suspend fun handleOpen(
        turnId: Long,
        cmd: ScreenCommand.Open,
        reading: ScreenReading.Outline,
    ) {
        val exact = ScreenCommands.exactMatches(cmd.name, reading.lines)
        when {
            exact.size == 1 -> {
                val res = tapWithGate(turnId, exact.single(), reading)
                trace("cmd=Open result=screen_$res")
                finishTap(turnId, res)
            }
            exact.size > 1 -> {
                promptChoices(turnId, exact)
                trace("cmd=Open result=choices(${pendingChoices?.size ?: 0})")
            }
            else -> {
                val app = findApp(cmd.name, apps())
                if (app != null) {
                    if (ScreenOutline.denied(app.packageName)) {
                        trace("cmd=Open result=app_denied")
                        fail(turnId, PRIVATE_SCREEN_SPEECH)
                    } else {
                        launch(app)
                        screen.appOpened()
                        trace("cmd=Open result=app_launched")
                        succeed(turnId)
                    }
                } else {
                    trace("cmd=Open result=none")
                    fail(turnId, "I can't find ${cmd.name}.")
                }
            }
        }
    }

    private suspend fun promptChoices(turnId: Long, matched: List<OutlineLine>) {
        val bounded = withContext(compute) {
            matched.map { it to screen.bounds(it.id) }
        }.sortedWith(
            compareBy({ it.second?.top ?: Int.MAX_VALUE }, { it.second?.left ?: Int.MAX_VALUE }),
        ).take(MAX_CHOICES)
        pendingChoices = bounded.map { it.first }
        outlines.value = bounded.mapNotNull { (_, r) -> r?.toOutline(strong = false) }
        say(turnId, "I see ${countWord(bounded.size)}. Which one?")
    }

    private suspend fun tapWithGate(
        turnId: Long,
        line: OutlineLine,
        reading: ScreenReading.Outline,
    ): TapResult {
        if (!ScreenTask.needsApproval(line)) {
            val ok = withContext(compute) { screen.tap(line.id) }
            return if (ok) TapResult.Tapped else TapResult.Failed
        }
        val editablesWithText = reading.lines.filter { it.node.editable && !it.node.password && !it.node.text.isNullOrBlank() && it.node.text != it.node.hint }
        val gateOutlines = withContext(compute) {
            buildList {
                screen.bounds(line.id)?.toOutline(strong = true)?.let(::add)
                for (ed in editablesWithText) {
                    if (ed.id != line.id) screen.bounds(ed.id)?.toOutline(strong = false)?.let(::add)
                }
            }
        }
        outlines.value = gateOutlines
        val buttonWords = line.name.ifBlank { line.tapText }.ifBlank { "this button" }.take(ScreenOutline.MAX_SHOWN)
        val typedWords = editablesWithText.mapNotNull { it.node.text?.trim()?.takeIf { t -> t.isNotEmpty() }?.take(ScreenOutline.MAX_SHOWN) }
        val prompt = if (typedWords.isEmpty()) {
            "Tap the tick to press $buttonWords."
        } else {
            "Tap the tick to press $buttonWords: ${typedWords.joinToString(", ")}"
        }
        val approved = awaitApproval(turnId, prompt)
        outlines.value = emptyList()
        if (!approved) return TapResult.Cancelled

        val fresh = withContext(compute) { screen.read(MAX_LINES) }
        val freshLine = (fresh as? ScreenReading.Outline)
            ?.takeIf { it.pkg == reading.pkg && !ScreenTask.asksForSecret(it) && ScreenTask.sameEditables(reading, it) }
            ?.let { ScreenTask.sameItem(line, it) }
        if (freshLine == null) {
            fail(turnId, SCREEN_CHANGED_SPEECH)
            return TapResult.Changed
        }
        val ok = withContext(compute) { screen.tap(freshLine.id) }
        return if (ok) TapResult.Tapped else TapResult.Failed
    }

    /** Enter in a chat's message box would send, so a box without "search" counts only if the page had none before. */
    private suspend fun pollForSearchBox(hadOtherBoxes: Boolean): PollResult {
        repeat(SEARCH_POLLS) {
            delay(SEARCH_POLL_MS)
            val r = withContext(compute) { screen.read(MAX_LINES) }
            when (r) {
                is ScreenReading.Denied -> return PollResult.Blocked(PRIVATE_SCREEN_SPEECH)
                ScreenReading.Empty -> Unit
                is ScreenReading.Outline -> {
                    if (ScreenTask.asksForSecret(r)) return PollResult.Blocked(SECRET_SPEECH)
                    val eds = r.lines.filter { it.node.editable && !it.node.password }
                    val box = eds.firstOrNull(::isSearchNamed) ?: eds.firstOrNull { it.node.focused }.takeIf { !hadOtherBoxes }
                    if (box != null) return PollResult.Found(box)
                }
            }
        }
        return PollResult.TimedOut
    }

    private suspend fun runTurn(turnId: Long, said: String) {
        trace("cmd=Turn result=start")
        val reply = StringBuilder()
        var outcomeHandled = false
        var outcomeFailed = false

        engine.run(turnId, said, emptyList(), hosted = false, fromVoice = true).collect { ev ->
            when (ev) {
                is TurnEvent.Status, TurnEvent.ReplyTainted -> Unit
                is TurnEvent.TextDelta -> reply.append(ev.text)
                is TurnEvent.LocalOutcome -> {
                    outcomeHandled = true
                    outcomeFailed = !handleLocalOutcome(turnId, ev.outcome)
                }
                is TurnEvent.ToolRequest -> handleToolRequest(turnId, ev)
                is TurnEvent.Done -> {
                    if (!outcomeHandled) {
                        val text = reply.toString().trim()
                        trace("cmd=Turn result=done")
                        if (text.isNotEmpty()) {
                            showOutcome(BubbleLook.Done)
                            say(turnId, text)
                        } else {
                            succeed(turnId)
                        }
                    } else {
                        trace("cmd=Turn result=${if (outcomeFailed) "local_failed" else "local_done"}")
                    }
                }
                is TurnEvent.Failed -> {
                    val text = reply.toString().trim().ifEmpty { ev.message }
                    trace("cmd=Turn result=failed")
                    fail(turnId, text)
                }
            }
        }
    }

    private suspend fun handleLocalOutcome(turnId: Long, outcome: AgentOutcome): Boolean = when (outcome) {
        is AgentOutcome.Answer -> {
            showOutcome(BubbleLook.Done)
            say(turnId, outcome.text)
            true
        }
        is AgentOutcome.Failure -> {
            fail(turnId, outcome.message)
            false
        }
        is AgentOutcome.Actions -> {
            val steps = tools.prepare(outcome.calls, clock())
            val unavail = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull()
            if (unavail != null) {
                fail(turnId, unavail.message)
                false
            } else if (steps.any { it is PreparedStep.ChooseContact }) {
                fail(turnId, MULTIPLE_CONTACTS_SPEECH)
                false
            } else {
                val ready = steps.filterIsInstance<PreparedStep.Ready>()
                val needsConfirm = outcome.calls.any { requiresConfirm(it.tool) }
                if (needsConfirm && !awaitApproval(turnId, "Tap the tick to ${ready.joinToString(", ") { it.description }}.")) {
                    closeChannel(turnId)
                    true
                } else {
                    val text = tools.runAll(ready).filter { it.isNotBlank() }.joinToString(". ")
                    if (text.isNotEmpty()) {
                        showOutcome(BubbleLook.Done)
                        say(turnId, text)
                    } else {
                        succeed(turnId)
                    }
                    true
                }
            }
        }
    }

    private suspend fun handleToolRequest(turnId: Long, ev: TurnEvent.ToolRequest) {
        try {
            when (val step = tools.prepare(listOf(ev.call), clock()).firstOrNull() ?: PreparedStep.Unavailable("Can't do that")) {
                is PreparedStep.Unavailable -> ev.reply.complete(ToolResult(step.message, isError = true))
                is PreparedStep.ChooseContact -> {
                    val names = step.options.joinToString { it.name }
                    ev.reply.complete(ToolResult("Multiple contacts matched: $names. Please specify which one.", isError = true))
                }
                is PreparedStep.Ready -> {
                    val needsConfirm = if (ev.decidedByCore) ev.requireConfirm else ev.requireConfirm || requiresConfirm(ev.call.tool)
                    if (needsConfirm) {
                        val approved = awaitApproval(turnId, "Tap the tick to ${step.description}.")
                        if (!approved) {
                            ev.reply.complete(ToolResult(AgentEngine.USER_CANCELLED, isError = true))
                            return
                        }
                        ev.accepted?.complete(Unit)
                    }
                    val text = tools.runAll(listOf(step)).firstOrNull()?.ifBlank { step.description } ?: step.description
                    ev.reply.complete(ToolResult(text, isError = false))
                }
            }
        } catch (e: CancellationException) {
            ev.reply.complete(ToolResult(AgentEngine.USER_CANCELLED, isError = true))
            throw e
        }
    }

    private suspend fun runGemma(turnId: Long, said: String, reading: ScreenReading.Outline) {
        val target = apps().firstOrNull { it.packageName == reading.pkg && !it.isWork }
            ?: apps().firstOrNull { it.packageName == reading.pkg }
            ?: AppEntry(
                id = reading.pkg,
                label = reading.pkg.substringAfterLast('.').ifEmpty { reading.pkg },
                packageName = reading.pkg,
                activityName = "",
                userSerial = 0L,
                isWork = false,
            )
        val reply = withContext(compute) {
            try {
                screenTask.run(
                    target = target,
                    goal = said,
                    status = {},
                    approve = { card ->
                        val actionText = card.substringAfter(": ", card)
                        awaitApproval(turnId, "Tap the tick to $actionText")
                    },
                    inPlace = true,
                )
            } catch (e: LlmError) {
                llmMessage(e)
            }
        }
        val firstLine = reply.lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val failed = GEMMA_FAIL_PREFIXES.any { firstLine.startsWith(it) } || reply.contains("needs your password or code")
        trace("cmd=Gemma result=${if (failed) "failed" else "done"}")
        showOutcome(if (failed) BubbleLook.Failed else BubbleLook.Done)
        if (firstLine.isNotEmpty()) say(turnId, firstLine)
    }

    private fun finishTap(turnId: Long, res: TapResult) {
        when (res) {
            TapResult.Tapped -> succeed(turnId)
            TapResult.Cancelled, TapResult.Changed -> closeChannel(turnId)
            TapResult.Failed -> fail(turnId, FAILED_SPEECH)
        }
    }

    private fun succeed(turnId: Long) {
        closeChannel(turnId)
        showOutcome(BubbleLook.Done)
    }

    private fun fail(turnId: Long, message: String) {
        showOutcome(BubbleLook.Failed)
        say(turnId, message)
    }

    /** A search bar that already holds a search has no "search" label, but a "Clear" button right after it. */
    private fun beforeClear(reading: ScreenReading.Outline): OutlineLine? = reading.lines.zipWithNext()
        .firstOrNull { (a, b) -> a.tappable && a.name.isNotEmpty() && !a.node.password && b.name.startsWith("clear", ignoreCase = true) }?.first

    private fun isSearchNamed(line: OutlineLine): Boolean =
        line.node.desc?.contains("search", ignoreCase = true) == true ||
            line.node.hint?.contains("search", ignoreCase = true) == true

    private fun ScreenRect.toOutline(strong: Boolean): Outline? =
        if (right > left && bottom > top) Outline(this, strong) else null

    private fun countWord(n: Int): String = when (n) {
        2 -> "two"
        3 -> "three"
        4 -> "four"
        5 -> "five"
        else -> n.toString()
    }

    private fun llmMessage(e: LlmError): String = when (e) {
        is LlmError.NotDownloaded -> PhoneBrain.DOWNLOAD_MESSAGE
        is LlmError.NotEnoughMemory -> e.message ?: PhoneBrain.OUT_OF_MEMORY
        is LlmError.OutOfMemory -> PhoneBrain.OUT_OF_MEMORY
        is LlmError.LoadFailed -> PhoneBrain.LOAD_FAILED
        else -> PhoneBrain.GENERATION_FAILED
    }

    companion object {
        const val MAX_LINES = 80
        const val MAX_CHOICES = 5
        private const val SEARCH_POLL_MS = 250L
        private const val SEARCH_POLLS = 12
        private const val KEY_MS = 60L
        private const val SUM_SETTLE_MS = 500L

        private val NUMBER = Regex("([-−]|minus)?\\s*(\\d[\\d,.]*)", RegexOption.IGNORE_CASE)

        /**
         * The answer in a calculator display's label, such as Samsung's "Minus 4 Calculation result". Null unless it
         * holds exactly one number: "7 Divided by 0" is still the sum, so there is no answer.
         */
        internal fun spokenNumber(label: String): String? =
            NUMBER.findAll(label).singleOrNull()?.let { (if (it.groupValues[1].isEmpty()) "" else "minus ") + it.groupValues[2] }

        const val PRIVATE_SCREEN_SPEECH = "That screen is private, so I won't read or touch it."
        const val EMPTY_SCREEN_SPEECH = "I can't see anything on the screen."
        const val SECRET_SPEECH = "That part is yours."
        const val SCREEN_CHANGED_SPEECH = "The screen changed, so I stopped."
        const val END_OF_LIST_SPEECH = "That's the end."
        const val TAP_BOX_SPEECH = "Tap a text box first."
        const val NO_ANSWER_SPEECH = "The calculator didn't show an answer."
        const val NO_SEARCH_SPEECH = "I can't find a search box here."
        const val FAILED_SPEECH = "That didn't work."
        const val MULTIPLE_CONTACTS_SPEECH = "Multiple contacts matched. Open NovaAgent to pick one."

        private val GEMMA_FAIL_PREFIXES = listOf(
            "I couldn't",
            "I got stuck",
            "I kept repeating",
            "I stopped",
            "The screen changed",
            "You didn't approve",
            "The phone brain",
            "Download the phone brain",
            "Not enough",
            "A private",
        )
    }
}
