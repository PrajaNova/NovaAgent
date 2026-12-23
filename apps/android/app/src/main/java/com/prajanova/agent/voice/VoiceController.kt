package com.prajanova.agent.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.asr.OmniStt
import com.prajanova.agent.voice.asr.MoonshineStt
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.audio.MicCapture
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.AudioTrackSink
import com.prajanova.agent.voice.tts.OmniTts
import com.prajanova.agent.voice.tts.SupertonicTts
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.SileroVad
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Voice state and policy: when to listen, speak or stop, spoken confirmation safety checks, the hands-free
 * loop and Talk mode. [Listener] hears the user, [Speaker] talks back with barge-in, and [VoiceEngines] loads
 * the native models lazily on first voice use so startup stays instant.
 */
class VoiceController internal constructor(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    initialHost: VoiceChatHost? = null,
    private val vadFactory: (File) -> VadEngine,
    /** The phone brain's own listening ([VoiceRoute.NATIVE]). */
    private val sttFactory: () -> SpeechToText,
    /** The phone brain's own voice; its argument gives the voice name (`female` or `male`) to speak in. */
    private val ttsFactory: (voice: () -> String) -> TtsEngine,
    /** The voice pack's listening (Moonshine) from its folder ([VoiceRoute.PACK]). */
    private val packSttFactory: (File) -> SpeechToText = { MoonshineStt(it) },
    /** The voice pack's voice (Supertonic) from its folder. */
    private val packTtsFactory: (File, PackVoice) -> TtsEngine = { dir, v -> SupertonicTts(dir, v.speakerId, v.speed) },
    /** The active model hears and speaks itself; read once per listen and reply, so it must be cheap. */
    private val nativeVoice: () -> Boolean = { true },
    private val audioSinkFactory: () -> AudioSink,
    private val micFactory: (echoCancel: Boolean, noiseReduction: Boolean) -> MicStream,
    private val hasMicPermission: () -> Boolean,
    private val requestMicPermission: () -> Unit,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val synthDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val audioDispatcher: CoroutineDispatcher? = null,
    private val vadDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val handsFreeTimeoutMs: Long = HANDS_FREE_TIMEOUT_MS,
    private val noSpeechTimeoutMs: Long = NO_SPEECH_TIMEOUT_MS,
    private val talkSilenceTimeoutMs: Long = TALK_SILENCE_TIMEOUT_MS,
    private val thinkingTimeoutMs: Long = THINKING_TIMEOUT_MS,
    /** Debug builds only: voice latency lines for the [AgentEngine.TIMING_LOG_TAG] log. */
    private val timingLog: ((String) -> Unit)? = null,
    /** Debug builds only: listen-end diagnostic lines for the NovaListen log. */
    private val trace: ((String) -> Unit)? = null,
    /**
     * Called each time listening starts, so the owner can load the reply model while the user is still
     * talking (loading it on the first message costs several seconds). Must return quickly.
     */
    private val onListeningStarted: () -> Unit = {},
    private val micOwner: MicOwner = MicOwner.shared,
) {
    constructor(
        context: Context,
        models: VoiceModelStore,
        scope: CoroutineScope,
        /** The phone brain (LFM3-Omni), which hears and speaks. */
        slot: MediaSlot,
        hasMicPermission: () -> Boolean = {
            ContextCompat.checkSelfPermission(context.applicationContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        requestMicPermission: () -> Unit = {},
        onListeningStarted: () -> Unit = {},
        nativeVoice: () -> Boolean = { true },
    ) : this(
        models = models,
        scope = scope,
        initialHost = null,
        vadFactory = { dir -> SileroVad(dir) },
        sttFactory = { OmniStt(slot, File(context.applicationContext.cacheDir, "voice")) },
        ttsFactory = { voice -> OmniTts(slot, voice) },
        nativeVoice = nativeVoice,
        audioSinkFactory = { AudioTrackSink(context.applicationContext) },
        micFactory = { echoCancel, noiseReduction ->
            MicCapture(context.applicationContext, echoCancel = echoCancel, noiseReduction = noiseReduction)
        },
        hasMicPermission = hasMicPermission,
        requestMicPermission = requestMicPermission,
        timingLog = if (BuildConfig.DEBUG) { msg -> Log.d(AgentEngine.TIMING_LOG_TAG, msg) } else null,
        trace = if (BuildConfig.DEBUG) { msg -> Log.d("NovaListen", msg) } else null,
        onListeningStarted = onListeningStarted,
    )


    internal val _phase = MutableStateFlow(VoicePhase.Idle)
    val phase: StateFlow<VoicePhase> = _phase.asStateFlow()

    internal val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    internal val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    internal val _talkMode = MutableStateFlow(false)
    val talkMode: StateFlow<Boolean> = _talkMode.asStateFlow()

    internal val _bubbleConversation = MutableStateFlow(false)
    val bubbleConversation: StateFlow<Boolean> = _bubbleConversation.asStateFlow()

    internal val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    internal var host: VoiceChatHost? = initialHost
    private var hostTurnsJob: Job? = null
    private var permissionRequester: (() -> Unit)? = null

    @Volatile internal var inForeground = true
    private var pendingPermMode: ListenMode? = null
    private var pendingResumeMode: ListenMode? = null
    private var pendingPermGrantedAtMs: Long = Long.MIN_VALUE

    /** Bumped by every listen, speak and stop; older work that sees a different value gives up. */
    @Volatile internal var sessionId = 0L
    internal var thinkingTimeoutJob: Job? = null
    private var consecutiveEmptyTranscripts = 0
    private var readAloudOnDone: (() -> Unit)? = null

    /** Set while Settings auditions a voice, since no chat host is attached then. */
    @Volatile private var previewSettings: LauncherSettings? = null

    private fun voiceSettings(): LauncherSettings? = previewSettings ?: host?.currentSettings()

    /** Which engine hears and speaks now: the setting and the active model, read once per listen or reply. */
    internal fun currentRoute(): VoiceRoute =
        voiceRoute(VoiceEngineChoice.fromName(voiceSettings()?.voiceEngine), nativeVoice())

    internal fun packVoice(): PackVoice {
        val s = voiceSettings() ?: LauncherSettings()
        return PackVoice(s.voiceSpeakerId, s.voiceSpeed)
    }

    internal val engines: VoiceEngines = VoiceEngines(
        models, scope, vadFactory, sttFactory,
        { ttsFactory { voiceSettings()?.voiceName ?: LauncherSettings.DEFAULT_VOICE } },
        packSttFactory, packTtsFactory,
        audioSinkFactory, synthDispatcher, audioDispatcher, vadDispatcher,
    )
    internal val speaker: Speaker = Speaker(
        this, engines, models, scope, micFactory, hasMicPermission, uptimeMs, vadDispatcher, clockMs, timingLog, micOwner,
    )
    internal val listener: Listener = Listener(
        this, engines, models, scope, micFactory, uptimeMs, vadDispatcher, clockMs, timingLog, trace, onListeningStarted, micOwner,
    )

    val outputLevel: StateFlow<Float> = speaker.outputLevel.asStateFlow()
    val readingAloud: StateFlow<Boolean> = speaker.readingAloud.asStateFlow()

    init {
        initialHost?.let { startCollectingTurns(it) }
    }

    /** Connects the active chat host (and optional UI permission launcher). */
    fun attach(chatHost: VoiceChatHost, onRequestMicPermission: (() -> Unit)? = null) {
        if (onRequestMicPermission != null) permissionRequester = onRequestMicPermission
        if (host === chatHost && hostTurnsJob?.isActive == true) return
        host = chatHost
        hostTurnsJob?.cancel()
        startCollectingTurns(chatHost)
    }

    fun detach(chatHost: VoiceChatHost) {
        if (host !== chatHost) return
        permissionRequester = null
        hostTurnsJob?.cancel()
        hostTurnsJob = null
        host = null
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
    }

    fun clearMessage() {
        _message.value = null
    }

    internal fun canRunVoice(): Boolean = inForeground || _bubbleConversation.value
    internal fun isLooping(): Boolean = _talkMode.value || _bubbleConversation.value
    private fun activeLoopMode(): ListenMode = if (_bubbleConversation.value) ListenMode.BUBBLE else ListenMode.TALK
    private fun activeMode(): ListenMode = when {
        _bubbleConversation.value -> ListenMode.BUBBLE
        _talkMode.value -> ListenMode.TALK
        else -> ListenMode.TAP
    }
    internal fun clearLoopModes() {
        _talkMode.value = false
        _bubbleConversation.value = false
    }
    internal fun clearLoopMode(mode: ListenMode?) {
        when (mode) {
            ListenMode.TALK -> _talkMode.value = false
            ListenMode.BUBBLE -> _bubbleConversation.value = false
            else -> Unit
        }
    }

    fun tapMic() {
        if (!canRunVoice()) return
        when (_phase.value) {
            VoicePhase.Speaking -> bargeIn()
            VoicePhase.Listening -> if (isLooping()) endTalkMode() else {
                speaker.clearPendingVoiceTurn()
                listener.stopListeningNow()
            }
            VoicePhase.Thinking,
            VoicePhase.Idle,
            -> {
                speaker.clearPendingVoiceTurn()
                startWithPermissionCheck(activeMode())
            }
        }
    }

    /** Enters continuous bubble conversation mode (runs even while NovaAgent is in the background). */
    fun startBubbleConversation() {
        if (_bubbleConversation.value) {
            if (_phase.value == VoicePhase.Speaking) bargeIn()
            return
        }
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
        consecutiveEmptyTranscripts = 0
        _bubbleConversation.value = true
        startWithPermissionCheck(ListenMode.BUBBLE)
    }

    /** Exits bubble conversation mode and stops any active microphone capture or speech playback. */
    fun endBubbleConversation() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
    }

    /** Re-opens the bubble mic when a turn settles without a spoken reply (no-op while speaking). */
    fun onBubbleTurnSettled() {
        if (!_bubbleConversation.value) return
        if (_phase.value == VoicePhase.Speaking || speaker.ttsPlaying || speaker.speakJob?.isActive == true || speaker.pendingReplyJob?.isActive == true) return
        if (_phase.value == VoicePhase.Listening && listener.activeListenMode == ListenMode.BUBBLE) return
        speaker.clearPendingVoiceTurn()
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        listener.launchListen(ListenMode.BUBBLE, timeoutMs = BUBBLE_SILENCE_TIMEOUT_MS)
    }

    /** Opens the bubble mic when a confirm card appears mid-turn so the user can answer by voice. */
    fun onBubbleCardShown() {
        if (!_bubbleConversation.value || _phase.value != VoicePhase.Thinking) return
        listener.launchListen(ListenMode.BUBBLE, timeoutMs = BUBBLE_SILENCE_TIMEOUT_MS)
    }

    /** Enters full-screen continuous Talk mode and starts listening immediately. */
    fun startTalkMode() {
        if (!inForeground) return
        if (_talkMode.value) {
            if (_phase.value == VoicePhase.Speaking) bargeIn()
            return
        }
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
        consecutiveEmptyTranscripts = 0
        _talkMode.value = true
        startWithPermissionCheck(ListenMode.TALK)
    }

    /** Exits Talk mode and stops any active microphone capture or speech playback. */
    fun endTalkMode() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
    }

    fun holdStart() {
        if (!inForeground) return
        if (_phase.value == VoicePhase.Speaking) speaker.stopSpeakingNow()
        if (_phase.value == VoicePhase.Listening) return
        speaker.clearPendingVoiceTurn()
        startWithPermissionCheck(ListenMode.HOLD)
    }

    fun holdEnd() {
        if (_phase.value == VoicePhase.Listening && listener.activeListenMode == ListenMode.HOLD) {
            listener.holdEndSignal?.complete(Unit)
        }
    }

    fun bargeIn() {
        if (_phase.value != VoicePhase.Speaking) return
        val stopOnly = speaker.readingAloudSession == sessionId
        readAloudOnDone = null
        speaker.stopSpeakingNow()
        speaker.clearPendingVoiceTurn()
        if (stopOnly) return
        val mode = activeMode()
        if (canRunVoice()) startWithPermissionCheck(mode)
    }

    fun onMicPermissionResult(granted: Boolean) {
        val mode = pendingPermMode
        pendingPermMode = null
        if (!granted) {
            pendingResumeMode = null
            pendingPermGrantedAtMs = Long.MIN_VALUE
            clearLoopModes()
            _message.value = "Microphone permission denied"
            _phase.value = VoicePhase.Idle
            return
        }
        if (mode != null) {
            if (inForeground || mode == ListenMode.BUBBLE) {
                pendingPermGrantedAtMs = Long.MIN_VALUE
                listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
            } else {
                pendingPermGrantedAtMs = uptimeMs()
                pendingResumeMode = mode
            }
        } else {
            pendingPermGrantedAtMs = Long.MIN_VALUE
        }
    }

    fun onAppBackground() {
        inForeground = false
        if (_bubbleConversation.value) return
        val keepTalkForPerm = pendingPermMode == ListenMode.TALK || pendingResumeMode == ListenMode.TALK
        stopAll(clearPendingTurn = true, clearPendingPerm = false, clearTalkMode = !keepTalkForPerm)
    }

    fun onAppForeground() {
        inForeground = true
        if (_bubbleConversation.value) return
        val mode = pendingResumeMode
        val fresh = isPendingGrantFresh()
        pendingResumeMode = null
        pendingPermGrantedAtMs = Long.MIN_VALUE
        if (mode != null && fresh) {
            listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
        } else if (_talkMode.value) {
            _talkMode.value = false
        }
    }

    /** Stops any active listening or speaking without leaving the foreground. */
    fun stop() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
    }

    /** Reads [text] aloud in full without opening the microphone during playback; runs [onDone] when finished. */
    fun readAloud(text: String, allowBackground: Boolean = false, onDone: (() -> Unit)? = null) {
        if (!canRunVoice() && !allowBackground) return
        val speakText = Markdown.speakable(text)
        if (speakText.isBlank()) {
            onDone?.invoke()
            return
        }
        speaker.stopSpeakingNow(clearReadingAloud = false)
        speaker.clearPendingVoiceTurn()
        readAloudOnDone = onDone
        speaker.startSpeakTurn(
            turnId = -1L,
            textFlow = flowOf(speakText),
            allowHandsFree = false,
            maxSentences = Int.MAX_VALUE,
            maxSeconds = Float.MAX_VALUE,
            allowBargeIn = false,
            openingOnly = false,
            allowBackground = allowBackground,
        )
    }

    private fun noSpeechTimeoutFor(mode: ListenMode): Long? = when (mode) {
        ListenMode.TAP -> noSpeechTimeoutMs
        ListenMode.HOLD -> null
        ListenMode.TALK -> talkSilenceTimeoutMs
        ListenMode.BUBBLE -> BUBBLE_SILENCE_TIMEOUT_MS
    }

    private fun startCollectingTurns(chatHost: VoiceChatHost) {
        hostTurnsJob = scope.launch {
            chatHost.speechTurns.collect { ev ->
                val settings = chatHost.currentSettings()
                val isTargetVoiceTurn = ev.fromVoice &&
                    speaker.pendingVoiceTurnId == ev.turnId &&
                    speaker.pendingReplyTurnId != ev.turnId &&
                    (settings.voiceReply || isLooping())
                if (!isTargetVoiceTurn || !canRunVoice()) return@collect
                val flow = chatHost.speechFlowFor(ev.turnId) ?: return@collect
                speaker.awaitAndSpeakReply(
                    turnId = ev.turnId,
                    textFlow = flow,
                    allowHandsFree = settings.voiceHandsFree,
                )
            }
        }
    }

    private fun isPendingGrantFresh(): Boolean =
        pendingPermGrantedAtMs != Long.MIN_VALUE && (uptimeMs() - pendingPermGrantedAtMs) < PENDING_PERM_TIMEOUT_MS

    private fun startWithPermissionCheck(mode: ListenMode) {
        pendingResumeMode = null
        pendingPermGrantedAtMs = Long.MIN_VALUE
        if (!hasMicPermission()) {
            pendingPermMode = mode
            (permissionRequester ?: requestMicPermission).invoke()
            return
        }
        listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
    }

    private fun enterThinking() {
        _phase.value = VoicePhase.Thinking
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = scope.launch {
            delay(thinkingTimeoutMs)
            thinkingTimeoutJob = null
            if (_phase.value == VoicePhase.Thinking && canRunVoice()) {
                val wasLoop = isLooping()
                if (wasLoop) {
                    val mode = activeLoopMode()
                    listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
                } else {
                    // Keep speaker.pendingVoiceTurnId (and speaker.pendingReplyJob) so a slow reply can still be spoken.
                    stopAll(clearPendingTurn = false, clearPendingPerm = false, clearTalkMode = true)
                }
            }
        }
    }

    internal fun finishNonSpeakingTurn(isTalk: Boolean) {
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (isTalk && isLooping() && canRunVoice()) {
            val mode = activeLoopMode()
            listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode), clearMessage = false)
        } else {
            _phase.value = VoicePhase.Idle
        }
    }

    internal fun handleTranscript(
        mySession: Long,
        rawText: String,
        startCard: VisibleVoiceCard?,
        audioStartMs: Long,
        aecActive: Boolean,
        /** The recording the transcript came from; a new turn hears it on its first step. */
        audioPath: String? = null,
    ) {
        if (sessionId != mySession || !canRunVoice()) return
        val isTalk = isLooping()
        val text = rawText.trim()
        if (text.isEmpty()) {
            _message.value = "Didn't catch that"
            if (isTalk && ++consecutiveEmptyTranscripts >= MAX_EMPTY_TALK_TRANSCRIPTS) {
                endTalkMode()
                return
            }
            finishNonSpeakingTurn(isTalk)
            return
        }
        consecutiveEmptyTranscripts = 0

        if (isTalk && TalkEndPhrases.isEndPhrase(text)) {
            endTalkMode()
            return
        }
        speaker.clearPendingVoiceTurn()

        val chatHost = host ?: run {
            clearLoopModes()
            _phase.value = VoicePhase.Idle
            return
        }
        val endCard = chatHost.visibleVoiceCard()

        if (startCard != null || endCard != null) {
            val sameCard = startCard != null && endCard != null && startCard.cardId == endCard.cardId
            if (!sameCard) {
                // Card changed or appeared mid-utterance: never approve or submit.
                _message.value = if (endCard != null) TAP_CARD_MESSAGE else SAY_AGAIN_MESSAGE
                finishNonSpeakingTurn(isTalk)
                return
            }
            val decision = SpokenConfirm.parse(text)
            if (decision == null) {
                // Ambiguous speech while a card is visible: take no action.
                _message.value = SAY_AGAIN_MESSAGE
                finishNonSpeakingTurn(isTalk)
                return
            }
            val ttsCooldownActive = !aecActive &&
                speaker.lastTtsStoppedAtMs != Long.MIN_VALUE &&
                (audioStartMs - speaker.lastTtsStoppedAtMs) < TTS_CONFIRM_COOLDOWN_MS
            if (ttsCooldownActive) {
                _message.value = TAP_CARD_MESSAGE
                finishNonSpeakingTurn(isTalk)
                return
            }
            when (decision) {
                SpokenDecision.YES -> {
                    when (endCard) {
                        is VisibleVoiceCard.Confirm -> {
                            if (!endCard.voiceConfirmable) {
                                speaker.speakNotice(mySession, TAP_REQUIRED_SPEECH)
                                return
                            }
                            if (audioStartMs - endCard.shownAtMs < PERMISSION_ARM_MS) {
                                _message.value = TAP_CARD_MESSAGE
                                finishNonSpeakingTurn(isTalk)
                                return
                            }
                            val shouldSpeakConfirm = isTalk || chatHost.currentSettings().voiceReply
                            speaker.pendingVoiceTurnId = if (shouldSpeakConfirm) endCard.turnId else null
                            if (!chatHost.confirmFromVoice(endCard.turnId, endCard.cardId)) {
                                speaker.pendingVoiceTurnId = null
                                _message.value = TAP_CARD_MESSAGE
                            }
                            if (!shouldSpeakConfirm || speaker.pendingVoiceTurnId == null) {
                                finishNonSpeakingTurn(isTalk)
                            } else {
                                enterThinking()
                            }
                        }
                        is VisibleVoiceCard.Other -> speaker.speakNotice(mySession, TAP_REQUIRED_SPEECH)
                    }
                }
                SpokenDecision.NO -> {
                    if (audioStartMs - endCard.shownAtMs < PERMISSION_ARM_MS) {
                        _message.value = TAP_CARD_MESSAGE
                        finishNonSpeakingTurn(isTalk)
                        return
                    }
                    if (!chatHost.cancelFromVoice(endCard.turnId, endCard.cardId)) _message.value = TAP_CARD_MESSAGE
                    finishNonSpeakingTurn(isTalk)
                }
            }
            return
        }

        enterThinking()
        val turnId = chatHost.submitFromVoice(text, audioPath)
        if (turnId == null) {
            _message.value = SAY_AGAIN_MESSAGE
            finishNonSpeakingTurn(isTalk)
            return
        }
        if (isTalk || chatHost.currentSettings().voiceReply) {
            speaker.pendingVoiceTurnId = turnId
            val flow = chatHost.speechFlowFor(turnId)
            if (flow != null) {
                speaker.awaitAndSpeakReply(
                    turnId = turnId,
                    textFlow = flow,
                    allowHandsFree = chatHost.currentSettings().voiceHandsFree,
                )
            }
        } else {
            thinkingTimeoutJob?.cancel()
            thinkingTimeoutJob = null
            _phase.value = VoicePhase.Idle
        }
    }

    internal fun finishSpeaking(mySession: Long, gotText: Boolean, allowHandsFree: Boolean) {
        if (sessionId != mySession) return
        val isReadingAloud = speaker.readingAloudSession == mySession
        val onDone = if (isReadingAloud) { readAloudOnDone.also { readAloudOnDone = null } } else null
        if (isReadingAloud) {
            speaker.readingAloudSession = -1L
            speaker.readingAloud.value = false
        }
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (!isReadingAloud && isLooping() && canRunVoice()) {
            val mode = activeLoopMode()
            listener.launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
        } else if (!isReadingAloud && gotText && allowHandsFree && inForeground && host?.currentSettings()?.voiceHandsFree == true) {
            listener.launchListen(ListenMode.TAP, timeoutMs = handsFreeTimeoutMs)
        } else {
            _phase.value = VoicePhase.Idle
            onDone?.invoke()
        }
    }

    /**
     * Speak a short fixed sample in the voice and pacing in [settings] so Settings can audition a choice
     * without running a real turn. The caller passes the settings because no chat host is attached while
     * Settings is open (HomeScreen detaches it), so reading them through the host would play the defaults.
     * Shows [VOICE_NEEDS_OMNI] when the phone brain can't speak.
     */
    suspend fun previewVoice(settings: LauncherSettings) {
        previewSettings = settings
        try {
            val speechPlayer = engines.ensurePlayer(currentRoute(), packVoice(), VoicePacing.fromName(settings.voicePacing).gapMs)
            if (speechPlayer == null) {
                _message.value = VOICE_PACK_MISSING
                return
            }
            val result = speechPlayer.speakStreaming(flowOf(VOICE_PREVIEW_SAMPLE), maxSentences = 4, maxSeconds = 12f)
            result.error?.let { _message.value = it.message }
        } finally {
            previewSettings = null
        }
    }

    private fun stopAll(
        clearPendingTurn: Boolean,
        clearPendingPerm: Boolean,
        clearTalkMode: Boolean = true,
    ) {
        sessionId++
        readAloudOnDone = null
        speaker.readingAloudSession = -1L
        speaker.readingAloud.value = false
        consecutiveEmptyTranscripts = 0
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (clearTalkMode) clearLoopModes()
        if (clearPendingTurn) speaker.clearPendingVoiceTurn()
        if (clearPendingPerm) {
            pendingPermMode = null
            pendingResumeMode = null
            pendingPermGrantedAtMs = Long.MIN_VALUE
        }
        if (speaker.ttsPlaying) {
            speaker.ttsPlaying = false
            speaker.lastTtsStoppedAtMs = uptimeMs()
        }
        listener.activeListenMode = null
        listener.holdEndSignal = null
        listener.listenJob?.cancel()
        listener.listenJob = null
        speaker.bargeInMonitorJob?.cancel()
        speaker.bargeInMonitorJob = null
        speaker.speakJob?.cancel()
        speaker.speakJob = null
        engines.player?.stop()
        _partial.value = ""
        _level.value = 0f
        speaker.outputLevel.value = 0f
        _phase.value = VoicePhase.Idle
    }

    fun shutdown() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
        engines.shutdown()
        hostTurnsJob?.cancel()
        hostTurnsJob = null
    }

    companion object {
        const val HANDS_FREE_TIMEOUT_MS = 6_000L
        const val NO_SPEECH_TIMEOUT_MS = 7_000L
        const val TALK_SILENCE_TIMEOUT_MS = 20_000L
        const val BUBBLE_SILENCE_TIMEOUT_MS = 12_000L
        const val THINKING_TIMEOUT_MS = 120_000L
        const val MAX_EMPTY_TALK_TRANSCRIPTS = 3
        const val VOICE_PREVIEW_SAMPLE = "Here's how I'll sound. I'll pause between sentences, like this."
        const val VOICE_MAX_SENTENCES = 2
        const val MORE_ON_SCREEN = "The rest is on your screen."
        const val ALL_ON_SCREEN = "It's on your screen."
        const val SINGLE_MAX_SECONDS = 30f
        const val TALK_MAX_SECONDS = 45f
        const val PENDING_PERM_TIMEOUT_MS = 10_000L
        const val TTS_CONFIRM_COOLDOWN_MS = 1_000L
        const val TAP_REQUIRED_SPEECH = "This one needs a tap."
        const val TAP_CARD_MESSAGE = "Tap the card"
        const val SAY_AGAIN_MESSAGE = "Say that again"
    }
}
