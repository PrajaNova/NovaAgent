package dev.nova.agent.agent.bubble

import android.util.Log
import dev.nova.agent.BuildConfig
import dev.nova.agent.agent.tools.OutlineLine
import dev.nova.agent.agent.tools.ScreenControl
import dev.nova.agent.agent.tools.ScreenOutline
import dev.nova.agent.agent.tools.ScreenReading
import dev.nova.agent.agent.tools.ScreenRect
import dev.nova.agent.agent.tools.findApp
import dev.nova.agent.apps.AppEntry
import dev.nova.agent.brain.PhoneBrain
import dev.nova.agent.brain.ScreenTask
import dev.nova.agent.brain.llm.LlmError
import dev.nova.agent.settings.LauncherSettings
import dev.nova.agent.ui.home.permissionClockMs
import dev.nova.agent.ui.home.PERMISSION_ARM_MS
import dev.nova.agent.voice.SpeechTurnEvent
import dev.nova.agent.voice.VisibleVoiceCard
import dev.nova.agent.voice.VoiceChatHost
import dev.nova.agent.voice.VoiceController
import dev.nova.agent.voice.VoicePhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class BubbleLook { Idle, Listening, Working, Speaking, Approval, Done, Failed }

data class Outline(val rect: ScreenRect, val strong: Boolean = false)

/**
 * Coordinates the floating voice bubble over other apps: attaches to the shared [VoiceController]
 * only while in use, runs instant local [ScreenCommands] first, gates risky taps behind tap-only
 * approval, and falls back to [ScreenTask] (`inPlace = true`) for anything else.
 */
class BubbleController(
    private val screen: ScreenControl,
    private val apps: () -> List<AppEntry>,
    private val launch: (AppEntry) -> Unit,
    private val screenTask: ScreenTask,
    private val voiceProvider: () -> VoiceController,
    private val settings: () -> LauncherSettings,
    private val hasMicPermission: () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val trace: (String) -> Unit = { if (BuildConfig.DEBUG) Log.d("NovaBubble", it) },
) : VoiceChatHost {
    private class PendingApproval(
        val turnId: Long,
        val cardId: String,
        val shownAtMs: Long,
        val deferred: CompletableDeferred<Boolean>,
    )

    private enum class TapResult { Tapped, Cancelled, Changed, Failed }

    private sealed interface PollResult {
        data class Found(val line: OutlineLine) : PollResult
        data class Blocked(val message: String) : PollResult
        data object TimedOut : PollResult
    }

    private val voicePhase = MutableStateFlow(VoicePhase.Idle)
    private val _working = MutableStateFlow(false)
    private val _approval = MutableStateFlow<PendingApproval?>(null)
    private val _outcome = MutableStateFlow<BubbleLook?>(null)
    private val _outlines = MutableStateFlow<List<Outline>>(emptyList())
    val outlines: StateFlow<List<Outline>> = _outlines.asStateFlow()

    val look: StateFlow<BubbleLook> = combine(
        _approval,
        voicePhase,
        _working,
        _outcome,
    ) { approval, phase, working, outcome ->
        when {
            approval != null -> BubbleLook.Approval
            phase == VoicePhase.Listening -> BubbleLook.Listening
            phase == VoicePhase.Speaking -> BubbleLook.Speaking
            working || phase == VoicePhase.Thinking -> BubbleLook.Working
            outcome != null -> outcome
            else -> BubbleLook.Idle
        }
    }.stateIn(scope, SharingStarted.Eagerly, BubbleLook.Idle)


    val inUse: Boolean
        get() = attachedVoice != null || _working.value || _approval.value != null

    @Volatile private var pendingChoices: List<OutlineLine>? = null
    private var attachedVoice: VoiceController? = null
    private var voicePhaseJob: Job? = null
    private var workJob: Job? = null
    private var outcomeJob: Job? = null
    private var nextTurnId = 1L
    private var approvalSeq = 0L
    private val speechChannels = mutableMapOf<Long, Channel<String>>()

    override val speechTurns: Flow<SpeechTurnEvent> = emptyFlow()

    override fun currentSettings(): LauncherSettings = settings().copy(
        voiceReply = true,
        voiceAlwaysSpeak = false,
        voiceHandsFree = pendingChoices != null,
    )

    override fun speechFlowFor(turnId: Long): Flow<String>? {
        val ch = synchronized(speechChannels) { speechChannels[turnId] } ?: return null
        return flow {
            try {
                for (delta in ch) emit(delta)
            } finally {
                synchronized(speechChannels) { speechChannels.remove(turnId, ch) }
            }
        }
    }

    override fun visibleVoiceCard(): VisibleVoiceCard? {
        val cur = _approval.value ?: return null
        return VisibleVoiceCard.Confirm(
            turnId = cur.turnId,
            cardId = cur.cardId,
            shownAtMs = cur.shownAtMs,
            voiceConfirmable = false,
        )
    }

    override fun submitFromVoice(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        val turnId = nextTurnId++
        synchronized(speechChannels) {
            speechChannels[turnId] = Channel(Channel.UNLIMITED)
        }
        val choices = pendingChoices
        pendingChoices = null
        _outlines.value = emptyList()
        outcomeJob?.cancel()
        _outcome.value = null
        workJob?.cancel()
        _working.value = true
        lateinit var job: Job
        // Posted, not immediate: the voice controller must get this turn's reply flow before the work can end.
        job = scope.launch(Dispatchers.Main) {
            try {
                execute(turnId, trimmed, choices)
            } finally {
                closeChannel(turnId)
                if (workJob === job) {
                    workJob = null
                    _working.value = false
                }
            }
        }
        workJob = job
        return turnId
    }

    override fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean = false

    override fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val cur = _approval.value ?: return false
        if (cur.turnId != turnId || cur.cardId != expectedCardId) return false
        if (uptimeMs() - cur.shownAtMs < PERMISSION_ARM_MS) return false
        cur.deferred.complete(false)
        return true
    }

    override fun markMoreOnScreen(turnId: Long) = Unit

    fun onBubbleTap() {
        when (look.value) {
            BubbleLook.Approval -> return
            BubbleLook.Working -> {
                stop()
                return
            }
            else -> Unit
        }
        outcomeJob?.cancel()
        outcomeJob = null
        _outcome.value = null
        val v = attachVoice()
        if (!hasMicPermission()) {
            trace("tap=no_mic_perm")
            showOutcome(BubbleLook.Failed)
            v.onAppForeground()
            v.readAloud(MIC_PERMISSION_SPEECH)
            return
        }
        v.onAppForeground()
        v.tapMic()
    }

    fun approve() {
        val cur = _approval.value ?: return
        // The tick can appear under a finger that was going for Stop.
        if (uptimeMs() - cur.shownAtMs < PERMISSION_ARM_MS) return
        cur.deferred.complete(true)
    }

    fun cancel() {
        _approval.value?.deferred?.complete(false)
    }

    fun stop() {
        workJob?.cancel()
        workJob = null
        _working.value = false
        pendingChoices = null
        _approval.value?.deferred?.complete(false)
        _approval.value = null
        _outlines.value = emptyList()
        outcomeJob?.cancel()
        outcomeJob = null
        _outcome.value = null
        synchronized(speechChannels) {
            speechChannels.values.forEach { it.close() }
            speechChannels.clear()
        }
        attachedVoice?.stop()
    }

    fun detach() {
        stop()
        val v = attachedVoice ?: return
        attachedVoice = null
        voicePhaseJob?.cancel()
        voicePhaseJob = null
        voicePhase.value = VoicePhase.Idle
        v.detach(this)
    }

    private fun attachVoice(): VoiceController {
        val v = voiceProvider()
        v.attach(this)
        if (attachedVoice !== v) {
            attachedVoice = v
            voicePhaseJob?.cancel()
            voicePhaseJob = scope.launch {
                v.phase.collect {
                    voicePhase.value = it
                    // Nobody answered "which one?": take the outlines away.
                    if (it == VoicePhase.Idle && pendingChoices != null && !_working.value) {
                        pendingChoices = null
                        _outlines.value = emptyList()
                    }
                }
            }
        }
        return v
    }

    private suspend fun execute(turnId: Long, said: String, choices: List<OutlineLine>?) {
        val pickedIndex = choices?.let { ScreenCommands.ordinal(said, it.size) }
        val cmd = if (pickedIndex != null) null else ScreenCommands.parse(said)
        val cmdName = when {
            pickedIndex != null -> "Ordinal"
            cmd != null -> cmd.javaClass.simpleName
            else -> "Gemma"
        }

        // Before reading: leaving must work on screens that can't be read.
        if (cmd is ScreenCommand.Back || cmd is ScreenCommand.Home) {
            val ok = withContext(compute) { screen.press(if (cmd is ScreenCommand.Home) "home" else "back") }
            trace("cmd=$cmdName result=$ok")
            if (ok) succeed(turnId) else fail(turnId, FAILED_SPEECH)
            return
        }

        val reading = readOutline(turnId, cmdName) ?: return

        if (pickedIndex != null && choices != null) {
            val freshLine = ScreenTask.sameItem(choices[pickedIndex], reading)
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

        ScreenCommands.sumKeys(said, reading.lines)?.takeIf { keys -> keys.none(ScreenTask::needsApproval) }?.let { keys ->
            pressSum(turnId, keys)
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
            ScreenCommand.Back, ScreenCommand.Home -> Unit // done above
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
        val directBox = editables.firstOrNull { it.node.focused && isSearchLike(it) }
            ?: editables.firstOrNull { isSearchNamed(it) }
            ?: beforeClear(reading)?.takeIf { it.node.editable }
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
        _outlines.value = bounded.mapNotNull { (_, r) -> r?.toOutline(strong = false) }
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
        _outlines.value = gateOutlines
        val buttonWords = line.name.ifBlank { line.tapText }.ifBlank { "this button" }.take(ScreenOutline.MAX_SHOWN)
        val typedWords = editablesWithText.mapNotNull { it.node.text?.trim()?.takeIf { t -> t.isNotEmpty() }?.take(ScreenOutline.MAX_SHOWN) }
        val prompt = if (typedWords.isEmpty()) {
            "Tap the tick to press $buttonWords."
        } else {
            "Tap the tick to press $buttonWords: ${typedWords.joinToString(", ")}"
        }
        val approved = awaitApproval(turnId, prompt)
        _outlines.value = emptyList()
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

    private suspend fun awaitApproval(turnId: Long, speech: String): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        _approval.value = PendingApproval(
            turnId = turnId,
            cardId = "bubble:$turnId:${++approvalSeq}",
            shownAtMs = uptimeMs(),
            deferred = deferred,
        )
        say(turnId, speech)
        return try {
            withTimeoutOrNull(APPROVAL_TIMEOUT_MS) { deferred.await() } ?: false
        } finally {
            _approval.value = null
            _outlines.value = emptyList()
        }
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

    private fun say(turnId: Long, text: String) {
        if (text.isBlank()) return
        val ch = synchronized(speechChannels) { speechChannels.remove(turnId) }
        if (ch != null) {
            ch.trySend(text)
            ch.close()
        } else {
            val v = attachVoice()
            v.onAppForeground()
            v.readAloud(text)
        }
    }

    private fun closeChannel(turnId: Long) {
        synchronized(speechChannels) { speechChannels.remove(turnId) }?.close()
    }

    private fun showOutcome(outcome: BubbleLook) {
        outcomeJob?.cancel()
        _outcome.value = outcome
        outcomeJob = scope.launch {
            delay(OUTCOME_HOLD_MS)
            _outcome.value = null
            outcomeJob = null
        }
    }

    /** A search bar that already holds a search has no "search" label, but a "Clear" button right after it. */
    private fun beforeClear(reading: ScreenReading.Outline): OutlineLine? = reading.lines.zipWithNext()
        .firstOrNull { (a, b) -> a.tappable && a.name.isNotEmpty() && !a.node.password && b.name.startsWith("clear", ignoreCase = true) }?.first

    private fun isSearchLike(line: OutlineLine): Boolean =
        isSearchNamed(line) || line.tapText.contains("search", ignoreCase = true)

    private fun isSearchNamed(line: OutlineLine): Boolean =
        line.name.contains("search", ignoreCase = true) || line.node.hint?.contains("search", ignoreCase = true) == true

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
        const val OUTCOME_HOLD_MS = 1_500L
        const val APPROVAL_TIMEOUT_MS = 25_000L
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

        const val MIC_PERMISSION_SPEECH = "Open NovaAgent and allow the microphone first."
        const val PRIVATE_SCREEN_SPEECH = "That screen is private, so I won't read or touch it."
        const val EMPTY_SCREEN_SPEECH = "I can't see anything on the screen."
        const val SECRET_SPEECH = "That part is yours."
        const val SCREEN_CHANGED_SPEECH = "The screen changed, so I stopped."
        const val END_OF_LIST_SPEECH = "That's the end."
        const val TAP_BOX_SPEECH = "Tap a text box first."
        const val NO_ANSWER_SPEECH = "The calculator didn't show an answer."
        const val NO_SEARCH_SPEECH = "I can't find a search box here."
        const val FAILED_SPEECH = "That didn't work."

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
