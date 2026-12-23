package com.prajanova.agent.platform.bubble

import android.util.Log
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.ui.chat.AgentCard
import com.prajanova.agent.ui.chat.ChatViewModel
import com.prajanova.agent.ui.chat.ThreadItem
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoicePhase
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
    /** The main model hears and speaks (LFM3 Omni); without it the bubble can't listen. */
    /** The chosen voice engine can run (the model's own voice, or the downloaded voice pack). */
    private val voiceEngineReady: suspend () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val trace: (String) -> Unit = { if (BuildConfig.DEBUG) Log.d("NovaBubble", it) },
    private val voiceSession: VoiceSession = NoVoiceSession,
) {
    private val voicePhase = MutableStateFlow(VoicePhase.Idle)
    private val _outcome = MutableStateFlow<BubbleLook?>(null)
    private var attachedVoice: VoiceController? = null
    private var voicePhaseJob: Job? = null
    private var voiceConversationJob: Job? = null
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
            if (!voiceEngineReady()) {
                // No voice to say why: the bubble shows it failed, and the chat's note says what to do.
                trace("tap=needs_omni")
                showOutcome(BubbleLook.Failed)
                return@launch
            }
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

    fun cancel() {
        val item = chat.state.value.thread.lastOrNull() as? ThreadItem.AgentItem ?: return
        if (!isConfirmCard(item.card)) return
        chat.onCancelCard(item.turnId)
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
        const val OUTCOME_HOLD_MS = 1_500L
        const val MIC_PERMISSION_SPEECH = "Open NovaAgent and allow the microphone first."
        const val PICK_IN_APP_SPEECH = "Open NovaAgent to pick one."
        const val PACK_MISSING_SPEECH = "Voice needs a download. Open NovaAgent to set it up."
    }
}
