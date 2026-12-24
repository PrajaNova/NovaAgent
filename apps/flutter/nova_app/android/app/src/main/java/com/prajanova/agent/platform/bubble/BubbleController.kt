package com.prajanova.agent.platform.bubble

import android.util.Log
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.app.flutter.AlwaysAllowStore
import com.prajanova.agent.app.flutter.HostCodec
import com.prajanova.agent.app.flutter.NoAlwaysAllow
import com.prajanova.agent.app.flutter.StepTracker
import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ChatViewModel
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.voice.Markdown
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoicePhase
import com.prajanova.agent.voice.permissionClockMs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

enum class BubbleLook { Idle, Listening, Working, Speaking, Approval, Done, Failed }

enum class BubbleStepState { Done, Running, Todo }

data class BubbleStep(val label: String, val state: BubbleStepState)

/** The card that rises above the bubble (apps/flutter/BUBBLE.md, "Looks"). */
sealed interface BubbleCard {
    /** [transcript] is what the recogniser heard so far; empty before the first word. */
    data class Listening(val transcript: String) : BubbleCard

    data class Working(val input: String, val steps: List<BubbleStep>) : BubbleCard

    /**
     * [verb] comes from [HostCodec.confirmLabel]; [danger] (deletes) shows Keep it / [verb] and never Always allow.
     * [alwaysLabel] is set only when nova-policy lets this exact call be saved. Taps count from [PERMISSION_ARM_MS]
     * after [shownAtMs].
     */
    data class Confirm(
        val input: String,
        val title: String,
        val lines: List<String>,
        val verb: String,
        val danger: Boolean,
        val alwaysLabel: String?,
        val shownAtMs: Long,
    ) : BubbleCard

    data class Result(val text: String, val failed: Boolean, val undoLabel: String? = null) : BubbleCard
}

/** Keeps the microphone foreground service running while a bubble conversation is active. */
interface VoiceSession {
    fun begin()
    fun end()
}

object NoVoiceSession : VoiceSession {
    override fun begin() = Unit
    override fun end() = Unit
}

/**
 * Hosts the floating voice bubble over other apps: attaches [chat] to the shared [VoiceController]
 * while in use, derives the bubble's look from [chat]'s active turn, and forwards tap, approve,
 * cancel and stop.
 */
class BubbleController(
    private val chat: ChatViewModel,
    private val voiceProvider: () -> VoiceController,
    private val hasMicPermission: () -> Boolean = { true },
    private val isVoicePackReady: suspend () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val trace: (String) -> Unit = { if (BuildConfig.DEBUG) Log.d("NovaBubble", it) },
    private val voiceSession: VoiceSession = NoVoiceSession,
    /** The ✓✓ always-allow list the chat's `chat.confirm` "always" saves to (`AppGraph.alwaysAllow`). */
    private val allow: () -> AlwaysAllowStore = { NoAlwaysAllow },
    private val uptimeMs: () -> Long = ::permissionClockMs,
) {
    private val voicePhase = MutableStateFlow(VoicePhase.Idle)
    private val voicePartial = MutableStateFlow("")
    private val steps = StepTracker()
    private val _outcome = MutableStateFlow<BubbleLook?>(null)
    private var attachedVoice: VoiceController? = null
    private var voicePhaseJob: Job? = null
    private var voiceConversationJob: Job? = null
    private var voicePartialJob: Job? = null
    private var startJob: Job? = null
    private var outcomeJob: Job? = null
    private var activeTurnId: Long? = null
    private var pickerPromptedTurnId: Long? = null
    private var promptedConfirmKey: String? = null
    private var packNoticeSpoken = false
    private var voiceSessionActive = false

    init {
        scope.launch {
            chat.state.collect { state ->
                val item = state.thread.lastOrNull() as? ThreadItem.AgentItem
                val card = item?.card
                if (item != null && isCardActive(card)) {
                    activeTurnId = item.turnId
                    outcomeJob?.cancel()
                    outcomeJob = null
                    _outcome.value = null
                    if (needsChatPicker(card)) {
                        if (pickerPromptedTurnId != item.turnId) {
                            pickerPromptedTurnId = item.turnId
                            attachedVoice?.readAloud(PICK_IN_APP_SPEECH, allowBackground = true)
                        }
                    } else {
                        pickerPromptedTurnId = null
                    }
                    val confirmKey = confirmCardKey(item.turnId, card)
                    if (confirmKey != null) {
                        val v = attachedVoice
                        if (v != null && promptedConfirmKey != confirmKey) {
                            promptedConfirmKey = confirmKey
                            v.onBubbleCardShown()
                        }
                    } else {
                        promptedConfirmKey = null
                    }
                } else if (item != null && item.turnId == activeTurnId) {
                    activeTurnId = null
                    pickerPromptedTurnId = null
                    promptedConfirmKey = null
                    when {
                        card is AgentCard.Fallback || (card is AgentCard.Stream && card.failed != null) -> {
                            showOutcome(BubbleLook.Failed)
                            attachedVoice?.onBubbleTurnSettled()
                        }
                        card is AgentCard.Done || card is AgentCard.Answer || (card is AgentCard.Stream && !card.running) -> {
                            showOutcome(BubbleLook.Done)
                            attachedVoice?.onBubbleTurnSettled()
                        }
                    }
                } else if (item == null) {
                    activeTurnId = null
                    pickerPromptedTurnId = null
                    promptedConfirmKey = null
                }
            }
        }
    }

    val look: StateFlow<BubbleLook> = combine(
        chat.state,
        voicePhase,
        _outcome,
    ) { state, phase, outcome ->
        val card = (state.thread.lastOrNull() as? ThreadItem.AgentItem)?.card
        when {
            isConfirmCard(card) -> BubbleLook.Approval
            phase == VoicePhase.Listening -> BubbleLook.Listening
            phase == VoicePhase.Speaking -> BubbleLook.Speaking
            isWorkingCard(card) || phase == VoicePhase.Thinking -> BubbleLook.Working
            outcome != null -> outcome
            else -> BubbleLook.Idle
        }
    }.stateIn(scope, SharingStarted.Eagerly, BubbleLook.Idle)

    /** The card above the bubble for [look], from the same chat state and voice flows. */
    val card: StateFlow<BubbleCard?> = combine(chat.state, look, voicePartial) { state, look, partial ->
        steps.observe(state)
        val item = state.thread.lastOrNull() as? ThreadItem.AgentItem
        cardFor(look, item, state.thread, partial)
    }.stateIn(scope, SharingStarted.Eagerly, null)

    val inUse: Boolean
        get() = attachedVoice != null || isCardActive(chat.state.value.card)

    fun onBubbleTap() {
        when (look.value) {
            BubbleLook.Approval -> return
            BubbleLook.Working -> {
                stop()
                return
            }
            BubbleLook.Listening, BubbleLook.Speaking -> {
                attachedVoice?.tapMic()
                return
            }
            else -> Unit
        }
        startConversation()
    }

    /** Starts a continuous bubble conversation (from a tap or, later, a wake word). */
    fun startConversation() {
        outcomeJob?.cancel()
        outcomeJob = null
        _outcome.value = null
        val v = attachVoice()
        if (!hasMicPermission()) {
            trace("tap=no_mic_perm")
            showOutcome(BubbleLook.Failed)
            v.readAloud(MIC_PERMISSION_SPEECH, allowBackground = true)
            return
        }
        startJob?.cancel()
        startJob = scope.launch {
            val ready = isVoicePackReady()
            if (attachedVoice !== v) return@launch
            beginVoiceSession()
            if (!ready && !packNoticeSpoken) {
                packNoticeSpoken = true
                trace("tap=pack_missing_notice")
                v.readAloud(PACK_MISSING_SPEECH, allowBackground = true) {
                    if (attachedVoice === v) v.startBubbleConversation()
                }
                return@launch
            }
            v.startBubbleConversation()
        }
    }

    /** Closes the bubble from the ✕ target: ends any conversation and detaches. */
    fun closeBubble() {
        attachedVoice?.endBubbleConversation()
        endVoiceSession()
        detach()
    }

    fun approve() {
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem ?: return
        if (!isConfirmCard(item.card)) return
        chat.onConfirm(item.turnId)
    }

    /**
     * ✓✓ Always allow, the way the chat's `chat.confirm` with choice "always" does it: save the card's exact call in
     * the always-allow list (nova-policy refuses what may not be saved, such as deletes; then it just runs once),
     * then run it. Ignored while the card isn't armed yet or offers no Always allow.
     */
    fun approveAlways() {
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem ?: return
        val confirm = confirmOf(item.card) ?: return
        if (confirm.alwaysLabel == null || HostCodec.confirmLabel(confirm.call).danger) return
        if (uptimeMs() - confirmShownAt(item.card) < PERMISSION_ARM_MS) return
        confirm.call?.let { allow().add(it) }
        chat.onConfirm(item.turnId)
    }

    fun cancel() {
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem ?: return
        if (!isConfirmCard(item.card)) return
        chat.onCancelCard(item.turnId)
    }

    /** Runs the last turn's undo through [ChatViewModel.undo], the same path `chat.undo` uses. */
    fun undo(): Boolean {
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem ?: return false
        return chat.undo(item.turnId)
    }

    fun stop() {
        startJob?.cancel()
        startJob = null
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem
        if (item != null && isCardActive(item.card)) {
            chat.onCancelCard(item.turnId)
        }
        activeTurnId = null
        outcomeJob?.cancel()
        outcomeJob = null
        _outcome.value = null
        attachedVoice?.endBubbleConversation()
    }

    fun detach() {
        startJob?.cancel()
        startJob = null
        chat.setBubbleActive(false)
        pickerPromptedTurnId = null
        promptedConfirmKey = null
        packNoticeSpoken = false
        val v = attachedVoice ?: return
        attachedVoice = null
        voicePhaseJob?.cancel()
        voicePhaseJob = null
        voiceConversationJob?.cancel()
        voiceConversationJob = null
        voicePartialJob?.cancel()
        voicePartialJob = null
        voicePartial.value = ""
        endVoiceSession()
        voicePhase.value = VoicePhase.Idle
        v.detach(chat)
    }

    private fun beginVoiceSession() {
        if (!voiceSessionActive) {
            voiceSessionActive = true
            voiceSession.begin()
        }
    }

    private fun endVoiceSession() {
        if (voiceSessionActive) {
            voiceSessionActive = false
            voiceSession.end()
        }
    }

    private fun attachVoice(): VoiceController {
        chat.setBubbleActive(true)
        val v = voiceProvider()
        v.attach(chat)
        if (attachedVoice !== v) {
            attachedVoice = v
            voicePhaseJob?.cancel()
            voicePhaseJob = scope.launch {
                v.phase.collect { voicePhase.value = it }
            }
            voicePartialJob?.cancel()
            voicePartialJob = scope.launch {
                v.partial.collect { voicePartial.value = it }
            }
            voiceConversationJob?.cancel()
            voiceConversationJob = scope.launch {
                var wasActive = v.bubbleConversation.value
                v.bubbleConversation.collect { active ->
                    if (wasActive && !active) endVoiceSession()
                    wasActive = active
                }
            }
        }
        return v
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

    private fun confirmOf(card: AgentCard?): AgentCard.Confirm? = when {
        card is AgentCard.Confirm -> card
        card is AgentCard.Stream && card.running -> card.toolCard as? AgentCard.Confirm
        else -> null
    }

    private fun confirmShownAt(card: AgentCard?): Long =
        if (card is AgentCard.Stream) card.toolCardShownAtMs else (card as? AgentCard.Confirm)?.shownAtMs ?: 0L

    private fun cardFor(look: BubbleLook, item: ThreadItem.AgentItem?, thread: List<ThreadItem>, partial: String): BubbleCard? {
        val card = item?.card
        val input = when {
            card is AgentCard.Stream -> card.input
            item != null -> (thread.lastOrNull { it.turnId == item.turnId && it is ThreadItem.UserMsg } as? ThreadItem.UserMsg)?.text.orEmpty()
            else -> ""
        }
        return when (look) {
            BubbleLook.Listening -> BubbleCard.Listening(partial)
            BubbleLook.Approval -> {
                val confirm = confirmOf(card) ?: return null
                val label = HostCodec.confirmLabel(confirm.call)
                BubbleCard.Confirm(
                    input = input,
                    title = confirm.title.takeIf { it.isNotBlank() && it != DEFAULT_CONFIRM_TITLE }
                        ?: (label.verb + (label.target?.let { " $it" } ?: "") + "?"),
                    lines = confirm.lines,
                    verb = label.verb,
                    danger = label.danger,
                    alwaysLabel = confirm.alwaysLabel?.takeIf { !label.danger },
                    shownAtMs = confirmShownAt(card),
                )
            }
            BubbleLook.Working -> BubbleCard.Working(
                input,
                if (card is AgentCard.Working) {
                    listOf(BubbleStep(card.label, BubbleStepState.Running))
                } else if (item == null) emptyList() else steps.steps(item.turnId).map { s ->
                    BubbleStep(
                        s.label,
                        when (s.state) {
                            "done" -> BubbleStepState.Done
                            "todo" -> BubbleStepState.Todo
                            else -> BubbleStepState.Running
                        },
                    )
                },
            )
            BubbleLook.Done, BubbleLook.Failed, BubbleLook.Speaking -> resultOf(card)
            BubbleLook.Idle -> null
        }
    }

    /** The finished turn's reply as plain text, or its failure; null while it still runs. */
    private fun resultOf(card: AgentCard?): BubbleCard.Result? = when (card) {
        is AgentCard.Stream -> when {
            card.running -> null
            card.failed != null -> BubbleCard.Result(card.failed.message, failed = true, undoLabel = card.undo?.label)
            else -> BubbleCard.Result(Markdown.speakable(card.text).ifBlank { card.text }, failed = false, undoLabel = card.undo?.label)
        }
        is AgentCard.Fallback -> BubbleCard.Result(card.message, failed = true)
        is AgentCard.Answer -> BubbleCard.Result(Markdown.speakable(card.text).ifBlank { card.text }, failed = false)
        is AgentCard.Done -> BubbleCard.Result(Markdown.speakable(card.text).ifBlank { card.text }, failed = false)
        else -> null
    }

    private fun confirmCardKey(turnId: Long, card: AgentCard?): String? {
        val (confirm, shownAtMs) = when {
            card is AgentCard.Confirm -> card to card.shownAtMs
            card is AgentCard.Stream && card.running && card.toolCard is AgentCard.Confirm ->
                card.toolCard to card.toolCardShownAtMs
            else -> return null
        }
        return if (confirm.id != 0L) "$turnId:id:${confirm.id}" else "$turnId:at:$shownAtMs"
    }

    private fun isConfirmCard(card: AgentCard?): Boolean =
        card is AgentCard.Confirm || (card is AgentCard.Stream && card.running && card.toolCard is AgentCard.Confirm)

    private fun isWorkingCard(card: AgentCard?): Boolean =
        card is AgentCard.Working || (card is AgentCard.Stream && card.running)

    private fun needsChatPicker(card: AgentCard?): Boolean {
        val inner = if (card is AgentCard.Stream && card.running) card.toolCard else card
        return inner is AgentCard.ChooseContact || inner is AgentCard.NeedsPermission
    }

    private fun isCardActive(card: AgentCard?): Boolean =
        isConfirmCard(card) || isWorkingCard(card) || needsChatPicker(card)

    companion object {
        /**
         * How long the Done/Failed look (and its result card) stays. BUBBLE.md proposes [PROPOSED_RESULT_HOLD_MS]
         * (4 s, long enough to read and tap Open chat).
         * TODO(owner): approve the longer hold, then set [USE_PROPOSED_RESULT_HOLD] to true.
         */
        val OUTCOME_HOLD_MS: Long get() = if (USE_PROPOSED_RESULT_HOLD) PROPOSED_RESULT_HOLD_MS else CURRENT_RESULT_HOLD_MS
        const val USE_PROPOSED_RESULT_HOLD = false
        const val CURRENT_RESULT_HOLD_MS = 1_500L
        const val PROPOSED_RESULT_HOLD_MS = 4_000L
        private const val DEFAULT_CONFIRM_TITLE = "Confirm"
        const val MIC_PERMISSION_SPEECH = "Open NovaAgent and allow the microphone first."
        const val PICK_IN_APP_SPEECH = "Open NovaAgent to pick one."
        const val PACK_MISSING_SPEECH = "Voice needs a download. Open NovaAgent to set it up."
    }
}
