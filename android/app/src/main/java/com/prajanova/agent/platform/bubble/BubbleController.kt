package com.prajanova.agent.platform.bubble

import android.util.Log
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.voice.permissionClockMs
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import com.prajanova.agent.voice.SpeechTurnEvent
import com.prajanova.agent.voice.VisibleVoiceCard
import com.prajanova.agent.voice.VoiceChatHost
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoicePhase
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
import kotlinx.coroutines.withTimeoutOrNull

import java.time.LocalDateTime
import uniffi.nova_ffi.TurnSource

enum class BubbleLook { Idle, Listening, Working, Speaking, Approval, Done, Failed }

data class Outline(val rect: ScreenRect, val strong: Boolean = false)

/**
 * Hosts the floating voice bubble over other apps: attaches to the shared [VoiceController] only while in use,
 * holds the bubble's look and its tap-only approval, and hands each spoken command to [ScreenCommandRunner].
 */
class BubbleController(
    private val screen: ScreenControl,
    private val apps: () -> List<AppEntry>,
    private val launch: (AppEntry) -> Unit,
    private val screenTask: ScreenTask,
    private val engine: TurnEngine,
    private val tools: StepExecutor,
    private val voiceProvider: () -> VoiceController,
    private val settings: () -> LauncherSettings,
    private val hasMicPermission: () -> Boolean = { true },
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val clock: () -> LocalDateTime = LocalDateTime::now,
    private val requiresConfirm: (String) -> Boolean = { CoreHolder.requiresConfirm(it, source = TurnSource.BUBBLE) },
    private val matchesSkill: (String) -> Boolean = { false },
    private val speakAloud: ((String) -> Unit)? = null,
    private val trace: (String) -> Unit = { if (BuildConfig.DEBUG) Log.d("NovaBubble", it) },
) : VoiceChatHost {
    private class PendingApproval(
        val turnId: Long,
        val cardId: String,
        val shownAtMs: Long,
        val deferred: CompletableDeferred<Boolean>,
    )

    private val voicePhase = MutableStateFlow(VoicePhase.Idle)
    private val _working = MutableStateFlow(false)
    private val _approval = MutableStateFlow<PendingApproval?>(null)
    private val _outcome = MutableStateFlow<BubbleLook?>(null)
    private val _outlines = MutableStateFlow<List<Outline>>(emptyList())
    val outlines: StateFlow<List<Outline>> = _outlines.asStateFlow()

    private val runner = ScreenCommandRunner(
        screen = screen,
        apps = apps,
        launch = launch,
        screenTask = screenTask,
        engine = engine,
        tools = tools,
        compute = compute,
        trace = trace,
        outlines = _outlines,
        say = ::say,
        showOutcome = ::showOutcome,
        closeChannel = ::closeChannel,
        awaitApproval = ::awaitApproval,
        clock = clock,
        requiresConfirm = requiresConfirm,
        matchesSkill = matchesSkill,
    )
    private var pendingChoices: List<OutlineLine>?
        get() = runner.pendingChoices
        set(value) { runner.pendingChoices = value }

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

    private var attachedVoice: VoiceController? = null
    private var voicePhaseJob: Job? = null
    private var workJob: Job? = null
    private var outcomeJob: Job? = null
    private var nextTurnId = 1_000_000_000L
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
                runner.execute(turnId, trimmed, choices)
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
    private fun say(turnId: Long, text: String) {
        if (text.isBlank()) return
        val ch = synchronized(speechChannels) { speechChannels.remove(turnId) }
        if (ch != null) {
            ch.trySend(text)
            ch.close()
        } else if (speakAloud != null) {
            speakAloud.invoke(text)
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

    companion object {
        const val OUTCOME_HOLD_MS = 1_500L
        const val APPROVAL_TIMEOUT_MS = 25_000L
        const val MIC_PERMISSION_SPEECH = "Open NovaAgent and allow the microphone first."
    }
}
