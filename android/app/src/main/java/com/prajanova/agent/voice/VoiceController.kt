package com.prajanova.agent.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.prajanova.agent.BuildConfig
import com.prajanova.agent.agent.AgentEngine
import com.prajanova.agent.settings.LauncherSettings
import com.prajanova.agent.ui.chat.Markdown
import com.prajanova.agent.ui.home.PERMISSION_ARM_MS
import com.prajanova.agent.ui.home.permissionClockMs
import com.prajanova.agent.voice.asr.LiveTranscriber
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.asr.WhisperStt
import com.prajanova.agent.voice.audio.MicCapture
import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.AudioTrackSink
import com.prajanova.agent.voice.tts.PocketTts
import com.prajanova.agent.voice.tts.SpeechLang
import com.prajanova.agent.voice.tts.SpeechPlayer
import com.prajanova.agent.voice.tts.SpeechText
import com.prajanova.agent.voice.tts.SystemTts
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.tts.TtsModelException
import com.prajanova.agent.voice.vad.DetectorEvent
import com.prajanova.agent.voice.vad.SileroVad
import com.prajanova.agent.voice.vad.SpeechDetector
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class VoicePhase { Idle, Listening, Thinking, Speaking }

/** Minimal identity snapshot of an actionable card for spoken confirmation safety checks. */
sealed interface VisibleVoiceCard {
    val turnId: Long
    val cardId: String
    val shownAtMs: Long

    data class Confirm(
        override val turnId: Long,
        override val cardId: String,
        override val shownAtMs: Long,
        val voiceConfirmable: Boolean,
    ) : VisibleVoiceCard

    data class Other(
        override val turnId: Long,
        override val cardId: String,
        override val shownAtMs: Long,
    ) : VisibleVoiceCard
}

data class SpeechTurnEvent(val turnId: Long, val fromVoice: Boolean)

/** Contract between [VoiceController] and the chat ViewModel. */
interface VoiceChatHost {
    fun currentSettings(): LauncherSettings
    val speechTurns: Flow<SpeechTurnEvent>
    fun speechFlowFor(turnId: Long): Flow<String>?
    fun visibleVoiceCard(): VisibleVoiceCard?
    fun submitFromVoice(text: String): Long?
    fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean
    fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean
    fun markMoreOnScreen(turnId: Long)
}

enum class SpokenDecision { YES, NO }

/**
 * Whole-utterance matcher for spoken confirmation and cancellation in English and Hindi.
 *
 * Leading/trailing punctuation is trimmed and internal commas are replaced with spaces before
 * collapsing whitespace and matching whole phrases (so `"Yes, do it"` matches `"yes do it"`, while
 * `"Yes, but wait"` remains unmatched and returns `null`).
 */
object SpokenConfirm {
    private val EDGE_PUNCT = Regex("""^[\s.,!?।॥"'`]+|[\s.,!?।॥"'`]+$""")
    private val WHITESPACE = Regex("""\s+""")

    private val YES_PHRASES = setOf(
        "yes", "yeah", "yes do it", "do it", "confirm",
        "haan", "haan ji", "haan karo",
        "हाँ", "हां", "हाँ जी", "हां जी", "हाँ करो", "हां करो",
    )

    private val NO_PHRASES = setOf(
        "no", "nope", "cancel", "stop", "deny",
        "nahi", "nahin", "na", "mat karo",
        "नहीं", "नही", "ना", "मत करो",
    )

    fun parse(transcript: String): SpokenDecision? {
        val norm = transcript
            .replace(EDGE_PUNCT, "")
            .replace(',', ' ')
            .trim()
            .replace(WHITESPACE, " ")
            .lowercase(Locale.ROOT)
        return when (norm) {
            in YES_PHRASES -> SpokenDecision.YES
            in NO_PHRASES -> SpokenDecision.NO
            else -> null
        }
    }
}

/** Whole-utterance matcher for Talk-mode exit phrases. */
object TalkEndPhrases {
    private val EDGE_PUNCT = Regex("""^[\s.,!?।॥"'`]+|[\s.,!?।॥"'`]+$""")
    private val WHITESPACE = Regex("""\s+""")
    private val PHRASES = setOf("stop", "bye", "goodbye", "that's all")

    fun isEndPhrase(transcript: String): Boolean {
        val norm = transcript
            .replace(EDGE_PUNCT, "")
            .replace(',', ' ')
            .trim()
            .replace(WHITESPACE, " ")
            .lowercase(Locale.ROOT)
        return norm in PHRASES
    }
}

/**
 * Coordinates on-device VAD/Whisper listening, spoken confirmation safety checks, streamed TTS
 * playback, barge-in, hands-free loop, Talk mode, and fallback to [SystemVoiceFallback] when models are absent.
 *
 * All native models and audio objects are created lazily on first voice use so startup stays instant.
 */
class VoiceController internal constructor(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    initialHost: VoiceChatHost? = null,
    private val vadFactory: (File) -> VadEngine,
    private val sttFactory: (File, englishOnly: Boolean) -> SpeechToText,
    private val pocketFactory: (File, Int, Float) -> TtsEngine,
    private val systemTtsFactory: (Float) -> TtsEngine,
    private val audioSinkFactory: () -> AudioSink,
    private val micFactory: (echoCancel: Boolean, noiseReduction: Boolean) -> MicStream,
    private val fallback: VoiceFallback,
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
    /**
     * Called each time listening starts, so the owner can load the reply model while the user is still
     * talking (loading it on the first message costs several seconds). Must return quickly.
     */
    private val onListeningStarted: () -> Unit = {},
) {
    constructor(
        context: Context,
        models: VoiceModelStore,
        scope: CoroutineScope,
        hasMicPermission: () -> Boolean = {
            ContextCompat.checkSelfPermission(context.applicationContext, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        },
        requestMicPermission: () -> Unit = {},
        onListeningStarted: () -> Unit = {},
    ) : this(
        models = models,
        scope = scope,
        initialHost = null,
        vadFactory = { dir -> SileroVad(dir) },
        sttFactory = { dir, englishOnly -> WhisperStt(dir, englishOnly = englishOnly) },
        pocketFactory = { dir, speakerId, speed -> PocketTts(dir, speakerId = speakerId, speed = speed) },
        systemTtsFactory = { speed -> SystemTts(context.applicationContext, speed = speed) },
        audioSinkFactory = { AudioTrackSink(context.applicationContext) },
        micFactory = { echoCancel, noiseReduction ->
            MicCapture(context.applicationContext, echoCancel = echoCancel, noiseReduction = noiseReduction)
        },
        fallback = SystemVoiceFallback(context.applicationContext),
        hasMicPermission = hasMicPermission,
        requestMicPermission = requestMicPermission,
        timingLog = if (BuildConfig.DEBUG) { msg -> Log.d(AgentEngine.TIMING_LOG_TAG, msg) } else null,
        onListeningStarted = onListeningStarted,
    )

    private enum class ListenMode { TAP, HOLD, TALK }
    private class StopCapture : CancellationException("stop capture")

    private class VadFrame(
        val events: List<DetectorEvent>,
        val speechSamples: Int,
        val audioSnapshot: FloatArray?,
        val speechStartLeadMs: Long,
        val eventTimeMs: Long,
        val aecActive: Boolean,
    )

    private val _phase = MutableStateFlow(VoicePhase.Idle)
    val phase: StateFlow<VoicePhase> = _phase.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _outputLevel = MutableStateFlow(0f)
    val outputLevel: StateFlow<Float> = _outputLevel.asStateFlow()

    private val _talkMode = MutableStateFlow(false)
    val talkMode: StateFlow<Boolean> = _talkMode.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val _readingAloud = MutableStateFlow(false)
    val readingAloud: StateFlow<Boolean> = _readingAloud.asStateFlow()

    private var host: VoiceChatHost? = initialHost
    private var hostTurnsJob: Job? = null
    private var permissionRequester: (() -> Unit)? = null

    @Volatile private var inForeground = true
    private var pendingPermMode: ListenMode? = null
    private var pendingResumeMode: ListenMode? = null
    private var pendingPermGrantedAtMs: Long = Long.MIN_VALUE
    private var activeListenMode: ListenMode? = null
    private var holdEndSignal: CompletableDeferred<Unit>? = null
    private var usingFallback = false

    @Volatile private var sessionId = 0L
    private var listenJob: Job? = null
    private var speakJob: Job? = null
    private var bargeInMonitorJob: Job? = null
    private var fallbackTimeoutJob: Job? = null
    private var thinkingTimeoutJob: Job? = null
    private var consecutiveEmptyTranscripts = 0

    private var cachedVad: VadEngine? = null
    private var cachedVadDir: File? = null
    private val vadMutex = Mutex()

    private var stt: SpeechToText? = null
    private var sttDir: File? = null
    private var sttEnglishOnly = false
    private var pocket: TtsEngine? = null
    private var pocketDir: File? = null
    private var pocketSpeakerId: Int = 0
    private var pocketSpeed: Float = 1.0f
    private var playerGapMs: Int = -1
    private var systemTts: TtsEngine? = null
    private var systemTtsSpeed: Float = 1.0f
    private var sink: AudioSink? = null
    private var player: SpeechPlayer? = null
    private var modelObserverJob: Job? = null
    private var downloadHintShown = false
    private var pendingVoiceTurnId: Long? = null
    private var pendingReplyTurnId: Long? = null
    private var pendingReplyJob: Job? = null

    @Volatile private var ttsPlaying = false
    @Volatile private var lastTtsStoppedAtMs = Long.MIN_VALUE
    @Volatile private var readingAloudSession = -1L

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

    fun tapMic() {
        if (!inForeground) return
        when (_phase.value) {
            VoicePhase.Speaking -> bargeIn()
            VoicePhase.Listening -> if (_talkMode.value) endTalkMode() else {
                clearPendingVoiceTurn()
                stopListeningNow()
            }
            VoicePhase.Thinking,
            VoicePhase.Idle,
            -> {
                clearPendingVoiceTurn()
                startWithPermissionCheck(if (_talkMode.value) ListenMode.TALK else ListenMode.TAP)
            }
        }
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
        if (_phase.value == VoicePhase.Speaking) stopSpeakingNow()
        if (_phase.value == VoicePhase.Listening) return
        clearPendingVoiceTurn()
        startWithPermissionCheck(ListenMode.HOLD)
    }

    fun holdEnd() {
        if (_phase.value == VoicePhase.Listening && activeListenMode == ListenMode.HOLD) {
            holdEndSignal?.complete(Unit)
            if (usingFallback) {
                fallback.stopListening()
            }
        }
    }

    fun bargeIn() {
        if (_phase.value != VoicePhase.Speaking) return
        val stopOnly = readingAloudSession == sessionId
        stopSpeakingNow()
        clearPendingVoiceTurn()
        if (stopOnly) return
        val mode = if (_talkMode.value) ListenMode.TALK else ListenMode.TAP
        if (inForeground) startWithPermissionCheck(mode)
    }

    fun onMicPermissionResult(granted: Boolean) {
        val mode = pendingPermMode
        pendingPermMode = null
        if (!granted) {
            pendingResumeMode = null
            pendingPermGrantedAtMs = Long.MIN_VALUE
            _talkMode.value = false
            _message.value = "Microphone permission denied"
            _phase.value = VoicePhase.Idle
            return
        }
        if (mode != null) {
            if (inForeground) {
                pendingPermGrantedAtMs = Long.MIN_VALUE
                launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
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
        val keepTalkForPerm = pendingPermMode == ListenMode.TALK || pendingResumeMode == ListenMode.TALK
        stopAll(clearPendingTurn = true, clearPendingPerm = false, clearTalkMode = !keepTalkForPerm)
    }

    fun onAppForeground() {
        inForeground = true
        val mode = pendingResumeMode
        val fresh = isPendingGrantFresh()
        pendingResumeMode = null
        pendingPermGrantedAtMs = Long.MIN_VALUE
        if (mode != null && fresh) {
            launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
        } else if (_talkMode.value) {
            _talkMode.value = false
        }
    }

    /** Stops any active listening or speaking without leaving the foreground. */
    fun stop() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
    }

    /** Reads [text] aloud in full without opening the microphone during or after playback. */
    fun readAloud(text: String) {
        if (!inForeground) return
        val speakText = Markdown.speakable(text)
        if (speakText.isBlank()) return
        stopSpeakingNow(clearReadingAloud = false)
        clearPendingVoiceTurn()
        startSpeakTurn(
            turnId = -1L,
            textFlow = flowOf(speakText),
            allowHandsFree = false,
            maxSentences = Int.MAX_VALUE,
            maxSeconds = Float.MAX_VALUE,
            allowBargeIn = false,
        )
    }

    private fun noSpeechTimeoutFor(mode: ListenMode): Long? = when (mode) {
        ListenMode.TAP -> noSpeechTimeoutMs
        ListenMode.HOLD -> null
        ListenMode.TALK -> talkSilenceTimeoutMs
    }

    private fun clearPendingVoiceTurn() {
        pendingVoiceTurnId = null
        pendingReplyTurnId = null
        pendingReplyJob?.cancel()
        pendingReplyJob = null
    }

    private fun startCollectingTurns(chatHost: VoiceChatHost) {
        hostTurnsJob = scope.launch {
            chatHost.speechTurns.collect { ev ->
                val settings = chatHost.currentSettings()
                val isTargetVoiceTurn = ev.fromVoice &&
                    pendingVoiceTurnId == ev.turnId &&
                    pendingReplyTurnId != ev.turnId &&
                    (settings.voiceReply || _talkMode.value)
                val shouldSpeak = isTargetVoiceTurn || (!ev.fromVoice && settings.voiceAlwaysSpeak)
                if (!shouldSpeak || !inForeground) return@collect
                val flow = chatHost.speechFlowFor(ev.turnId) ?: return@collect
                if (isTargetVoiceTurn) {
                    awaitAndSpeakReply(
                        turnId = ev.turnId,
                        textFlow = flow,
                        allowHandsFree = settings.voiceHandsFree,
                    )
                } else {
                    startSpeakTurn(ev.turnId, flow, allowHandsFree = false)
                }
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
        launchListen(mode, timeoutMs = noSpeechTimeoutFor(mode))
    }

    private fun launchListen(mode: ListenMode, timeoutMs: Long?, clearMessage: Boolean = true) {
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        stopSpeakingNow()
        val prevListen = listenJob
        val prevBarge = bargeInMonitorJob
        val mySession = ++sessionId
        activeListenMode = mode
        usingFallback = false
        val holdSignal = if (mode == ListenMode.HOLD) CompletableDeferred<Unit>() else null
        holdEndSignal = holdSignal
        _partial.value = ""
        _level.value = 0f
        if (clearMessage) _message.value = null
        _phase.value = VoicePhase.Listening
        prewarmSpeech()
        onListeningStarted()

        listenJob = scope.launch {
            try {
                prevBarge?.cancelAndJoin()
                prevListen?.cancelAndJoin()
                ensureModelObserver()
                val vadDir = models.ready(VoiceModelId.VAD)
                val currentStt = ensureStt()
                if (vadDir == null || currentStt == null) {
                    runFallbackListen(mySession, holdSignal, timeoutMs)
                    return@launch
                }
                val vad = try {
                    ensureVad(vadDir)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    runFallbackListen(mySession, holdSignal, timeoutMs)
                    return@launch
                }
                runOnDeviceListen(mySession, mode, vad, currentStt, holdSignal, timeoutMs)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (sessionId == mySession) {
                    _talkMode.value = false
                    _partial.value = ""
                    _level.value = 0f
                    _phase.value = VoicePhase.Idle
                    _message.value = t.message?.takeIf { it.isNotBlank() } ?: "Voice input failed"
                }
            }
        }
    }

    private fun runFallbackListen(
        mySession: Long,
        holdSignal: CompletableDeferred<Unit>?,
        timeoutMs: Long?,
    ) {
        if (sessionId != mySession || !inForeground) return
        if (holdSignal?.isCompleted == true) {
            _partial.value = ""
            _phase.value = VoicePhase.Idle
            return
        }
        usingFallback = true
        val micTapMs = uptimeMs()
        if (!downloadHintShown) {
            downloadHintShown = true
            _message.value = "Download better voice in Settings"
        }
        val startCard = host?.visibleVoiceCard()
        if (timeoutMs != null) {
            fallbackTimeoutJob?.cancel()
            fallbackTimeoutJob = scope.launch {
                delay(timeoutMs)
                if (sessionId == mySession && _phase.value == VoicePhase.Listening && usingFallback) {
                    sessionId++
                    usingFallback = false
                    fallback.stopListening()
                    if (activeListenMode == ListenMode.TALK) _talkMode.value = false
                    _partial.value = ""
                    _level.value = 0f
                    _phase.value = VoicePhase.Idle
                }
            }
        }
        fallback.startListening(
            onPartial = { text ->
                if (sessionId == mySession) {
                    if (text.isNotEmpty()) clearPendingVoiceTurn()
                    fallbackTimeoutJob?.cancel()
                    _partial.value = text
                }
            },
            onResult = { text ->
                fallbackTimeoutJob?.cancel()
                scope.launch {
                    if (sessionId != mySession) return@launch
                    usingFallback = false
                    _partial.value = ""
                    handleTranscript(
                        mySession = mySession,
                        rawText = text,
                        startCard = startCard,
                        audioStartMs = micTapMs,
                        aecActive = false,
                        usedFallback = true,
                    )
                }
            },
            onError = { err ->
                fallbackTimeoutJob?.cancel()
                if (sessionId == mySession) {
                    usingFallback = false
                    _talkMode.value = false
                    _partial.value = ""
                    _level.value = 0f
                    _phase.value = VoicePhase.Idle
                    if (err.isNotBlank()) _message.value = err
                }
            },
        )
    }

    private suspend fun runOnDeviceListen(
        mySession: Long,
        mode: ListenMode,
        vad: VadEngine,
        currentStt: SpeechToText,
        holdSignal: CompletableDeferred<Unit>?,
        timeoutMs: Long?,
    ) {
        val echoCancel = shouldUseEchoCancel()
        val captureSettings = host?.currentSettings() ?: LauncherSettings()
        val endSilenceMs = ListenSensitivity.fromName(captureSettings.voiceListenSensitivity).endSilenceMs
        val mic = micFactory(echoCancel, captureSettings.voiceNoiseReduction)
        val transcriber = LiveTranscriber(currentStt, scope, clockMs = clockMs)
        var speechStarted = false
        var inHangover = false
        var lastSpeechSamples = 0
        var audioStartMs = 0L
        var sessionAecActive = false
        var startCard: VisibleVoiceCard? = null
        var endAudio: FloatArray? = null
        var endedByVad = false
        var endedInHangover = false
        var holdEnded = false
        var partialJob: Job? = null
        var timeoutJob: Job? = null
        val holdAudioRef = AtomicReference<FloatArray?>(null)
        val endedByVadFlag = AtomicBoolean(false)
        val speechStartedFlag = AtomicBoolean(false)
        val audioStartMsRef = AtomicLong(0L)
        val sessionAecRef = AtomicBoolean(false)
        val fallbackStartCard = host?.visibleVoiceCard()

        val detectorFlow = flow {
            vadMutex.withLock {
                val detector = SpeechDetector(vad, endSilenceMs = endSilenceMs, maxUtteranceMs = VoiceTuning.MAX_UTTERANCE_MS)
                detector.reset()
                var localSpeechStarted = false
                var localInHangover = false
                try {
                    mic.frames().collect { frame ->
                        if (sessionId != mySession || !inForeground) throw StopCapture()
                        val events = detector.feed(frame)
                        val endsOrEntersHangover = events.any {
                            it is DetectorEvent.SpeechEnd || it is DetectorEvent.SpeechEnding
                        }
                        var audioSnapshot: FloatArray? = null
                        var startLeadMs = 0L
                        var eventTimeMs = 0L
                        var speechEndAudio: FloatArray? = null
                        for (ev in events) {
                            when (ev) {
                                DetectorEvent.SpeechStart -> {
                                    localSpeechStarted = true
                                    localInHangover = false
                                    eventTimeMs = uptimeMs()
                                    startLeadMs = detector.speechStartLeadMs
                                    speechStartedFlag.set(true)
                                    audioStartMsRef.set(eventTimeMs - startLeadMs)
                                    sessionAecRef.set(mic.aecActive)
                                    if (transcriber.canSchedulePartial()) {
                                        audioSnapshot = detector.currentAudio()
                                    }
                                }
                                DetectorEvent.SpeechEnding -> {
                                    localInHangover = true
                                }
                                DetectorEvent.SpeechResumed -> {
                                    localInHangover = false
                                    if (transcriber.canSchedulePartial()) {
                                        audioSnapshot = detector.currentAudio()
                                    }
                                }
                                is DetectorEvent.SpeechEnd -> {
                                    speechEndAudio = ev.audio
                                    endedByVadFlag.set(true)
                                }
                                is DetectorEvent.Level -> {
                                    if (localSpeechStarted && !endsOrEntersHangover && !localInHangover &&
                                        audioSnapshot == null && transcriber.canSchedulePartial()
                                    ) {
                                        audioSnapshot = detector.currentAudio()
                                    }
                                }
                            }
                        }
                        emit(
                            VadFrame(
                                events = events,
                                speechSamples = detector.currentSpeechSamples,
                                audioSnapshot = audioSnapshot,
                                speechStartLeadMs = startLeadMs,
                                eventTimeMs = eventTimeMs,
                                aecActive = mic.aecActive,
                            ),
                        )
                        if (speechEndAudio != null) throw StopCapture()
                    }
                } finally {
                    if (localSpeechStarted && !endedByVadFlag.get()) {
                        holdAudioRef.set(detector.currentAudio())
                    }
                }
            }
        }.flowOn(vadDispatcher)

        try {
            coroutineScope {
                val captureJob = launch {
                    detectorFlow.collect { frame ->
                        if (sessionId != mySession || !inForeground) throw StopCapture()
                        val events = frame.events
                        val endsOrEntersHangover = events.any {
                            it is DetectorEvent.SpeechEnd || it is DetectorEvent.SpeechEnding
                        }
                        for (ev in events) {
                            when (ev) {
                                is DetectorEvent.Level -> {
                                    _level.value = ev.rms
                                    if (speechStarted && !endsOrEntersHangover && frame.speechSamples > 0) {
                                        lastSpeechSamples = frame.speechSamples
                                    }
                                    if (speechStarted && !endsOrEntersHangover && !inHangover) {
                                        frame.audioSnapshot?.let {
                                            if (transcriber.canSchedulePartial()) transcriber.onAudio(it)
                                        }
                                    }
                                }
                                DetectorEvent.SpeechStart -> {
                                    clearPendingVoiceTurn()
                                    timeoutJob?.cancel()
                                    speechStarted = true
                                    inHangover = false
                                    audioStartMs = frame.eventTimeMs - frame.speechStartLeadMs
                                    sessionAecActive = frame.aecActive
                                    startCard = host?.visibleVoiceCard()
                                    lastSpeechSamples = frame.speechSamples
                                    if (partialJob == null) {
                                        partialJob = launch {
                                            transcriber.partial.collect { _partial.value = it }
                                        }
                                    }
                                    frame.audioSnapshot?.let {
                                        if (transcriber.canSchedulePartial()) transcriber.onAudio(it)
                                    }
                                }
                                DetectorEvent.SpeechEnding -> {
                                    inHangover = true
                                    transcriber.onSpeechEnding()
                                }
                                DetectorEvent.SpeechResumed -> {
                                    inHangover = false
                                    transcriber.onSpeechResumed()
                                    if (frame.speechSamples > 0) {
                                        lastSpeechSamples = frame.speechSamples
                                    }
                                    frame.audioSnapshot?.let {
                                        if (transcriber.canSchedulePartial()) transcriber.onAudio(it)
                                    }
                                }
                                is DetectorEvent.SpeechEnd -> {
                                    endAudio = ev.audio
                                    endedByVad = true
                                    endedInHangover = inHangover
                                }
                            }
                        }
                    }
                }

                timeoutJob = if (timeoutMs != null) {
                    launch {
                        withTimeoutOrNull(timeoutMs) {
                            captureJob.join()
                        } ?: run {
                            if (!speechStartedFlag.get() && sessionId == mySession) {
                                captureJob.cancel(StopCapture())
                            }
                        }
                    }
                } else {
                    null
                }

                val holdWatchJob = if (holdSignal != null) {
                    launch {
                        holdSignal.await()
                        holdEnded = true
                        if (sessionId == mySession) captureJob.cancel(StopCapture())
                    }
                } else {
                    null
                }

                captureJob.join()
                timeoutJob?.cancel()
                holdWatchJob?.cancel()
                partialJob?.cancel()
            }
        } catch (e: MicException) {
            if (sessionId == mySession) {
                _talkMode.value = false
                _partial.value = ""
                _level.value = 0f
                _phase.value = VoicePhase.Idle
                _message.value = e.message ?: "Microphone unavailable"
            }
            return
        } catch (e: CancellationException) {
            if (e !is StopCapture) throw e
        } finally {
            partialJob?.cancel()
            _level.value = 0f
        }

        if (sessionId != mySession || !inForeground) return

        val finishAudio = when {
            endedByVad -> {
                val raw = endAudio!!
                if (endedInHangover &&
                    transcriber.reusablePartialSamples > 0 &&
                    transcriber.reusablePartialSamples == lastSpeechSamples
                ) {
                    raw.copyOf(lastSpeechSamples)
                } else {
                    raw
                }
            }
            holdEnded && speechStartedFlag.get() -> holdAudioRef.get()
            else -> null
        }

        if (finishAudio == null || finishAudio.isEmpty()) {
            if (mode == ListenMode.TALK) _talkMode.value = false
            _partial.value = ""
            _phase.value = VoicePhase.Idle
            return
        }

        val finishStartMs = clockMs()
        val transcript = try {
            transcriber.finish(finishAudio).also {
                // 16 kHz mono: samples / 16 = ms. Excludes the VAD hangover before capture ends.
                timingLog?.invoke("stt audio=${finishAudio.size / 16}ms captureEnd→text=${clockMs() - finishStartMs}ms")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isSttUsable(currentStt)) releaseStt()
            if (sessionId == mySession) {
                _talkMode.value = false
                _partial.value = ""
                _phase.value = VoicePhase.Idle
                _message.value = e.message ?: "Speech recognition failed"
            }
            return
        }

        if (sessionId != mySession || !inForeground) return
        _partial.value = ""
        handleTranscript(
            mySession = mySession,
            rawText = transcript.text,
            startCard = if (speechStarted) startCard else fallbackStartCard,
            audioStartMs = if (speechStarted) audioStartMs else audioStartMsRef.get(),
            aecActive = if (speechStarted) sessionAecActive else sessionAecRef.get(),
            usedFallback = false,
        )
    }

    private fun shouldUseEchoCancel(): Boolean =
        ttsPlaying || (lastTtsStoppedAtMs != Long.MIN_VALUE && (uptimeMs() - lastTtsStoppedAtMs) < TTS_CONFIRM_COOLDOWN_MS)

    private fun enterThinking() {
        _phase.value = VoicePhase.Thinking
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = scope.launch {
            delay(thinkingTimeoutMs)
            thinkingTimeoutJob = null
            if (_phase.value == VoicePhase.Thinking && inForeground) {
                val wasTalk = _talkMode.value
                if (wasTalk) {
                    launchListen(ListenMode.TALK, timeoutMs = talkSilenceTimeoutMs)
                } else {
                    // Keep pendingVoiceTurnId (and pendingReplyJob) so a slow reply can still be spoken.
                    stopAll(clearPendingTurn = false, clearPendingPerm = false, clearTalkMode = true)
                }
            }
        }
    }

    private fun finishNonSpeakingTurn(isTalk: Boolean) {
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (isTalk && _talkMode.value && inForeground) {
            launchListen(ListenMode.TALK, timeoutMs = talkSilenceTimeoutMs, clearMessage = false)
        } else {
            _phase.value = VoicePhase.Idle
        }
    }

    private fun handleTranscript(
        mySession: Long,
        rawText: String,
        startCard: VisibleVoiceCard?,
        audioStartMs: Long,
        aecActive: Boolean,
        usedFallback: Boolean,
    ) {
        if (sessionId != mySession || !inForeground) return
        val isTalk = _talkMode.value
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
        clearPendingVoiceTurn()

        val chatHost = host ?: run {
            _talkMode.value = false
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
                lastTtsStoppedAtMs != Long.MIN_VALUE &&
                (audioStartMs - lastTtsStoppedAtMs) < TTS_CONFIRM_COOLDOWN_MS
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
                                speakNotice(mySession, TAP_REQUIRED_SPEECH, usedFallback)
                                return
                            }
                            if (audioStartMs - endCard.shownAtMs < PERMISSION_ARM_MS) {
                                _message.value = TAP_CARD_MESSAGE
                                finishNonSpeakingTurn(isTalk)
                                return
                            }
                            val shouldSpeakConfirm = isTalk || chatHost.currentSettings().voiceReply
                            pendingVoiceTurnId = if (shouldSpeakConfirm) endCard.turnId else null
                            if (!chatHost.confirmFromVoice(endCard.turnId, endCard.cardId)) {
                                pendingVoiceTurnId = null
                                _message.value = TAP_CARD_MESSAGE
                            }
                            if (!shouldSpeakConfirm || pendingVoiceTurnId == null) {
                                finishNonSpeakingTurn(isTalk)
                            } else {
                                enterThinking()
                            }
                        }
                        is VisibleVoiceCard.Other -> speakNotice(mySession, TAP_REQUIRED_SPEECH, usedFallback)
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
        val turnId = chatHost.submitFromVoice(text)
        if (turnId == null) {
            _message.value = SAY_AGAIN_MESSAGE
            finishNonSpeakingTurn(isTalk)
            return
        }
        if (isTalk || chatHost.currentSettings().voiceReply) {
            pendingVoiceTurnId = turnId
            val flow = chatHost.speechFlowFor(turnId)
            if (flow != null) {
                awaitAndSpeakReply(
                    turnId = turnId,
                    textFlow = flow,
                    allowHandsFree = chatHost.currentSettings().voiceHandsFree,
                    preferFallback = usedFallback,
                )
            }
        } else {
            thinkingTimeoutJob?.cancel()
            thinkingTimeoutJob = null
            _phase.value = VoicePhase.Idle
        }
    }

    /**
     * Waits for the first non-empty delta on [textFlow] before starting TTS playback, so a Thinking
     * timeout can return the UI to Idle or Listening without severing the reply stream.
     */
    private fun awaitAndSpeakReply(
        turnId: Long,
        textFlow: Flow<String>,
        allowHandsFree: Boolean,
        preferFallback: Boolean = false,
    ) {
        pendingReplyJob?.cancel()
        pendingReplyTurnId = turnId
        pendingReplyJob = scope.launch {
            val myJob = coroutineContext[Job]
            var bridged: Channel<String>? = null
            try {
                textFlow.collect { delta ->
                    if (bridged == null) {
                        if (pendingVoiceTurnId != turnId) throw CancellationException("stale turn")
                        if (delta.isEmpty()) return@collect
                        val settings = host?.currentSettings()
                        if (!inForeground || (!_talkMode.value && settings?.voiceReply != true)) {
                            clearPendingVoiceTurn()
                            throw CancellationException("not speakable")
                        }
                        pendingVoiceTurnId = null
                        pendingReplyTurnId = null
                        if (pendingReplyJob === myJob) pendingReplyJob = null
                        val ch = Channel<String>(Channel.UNLIMITED)
                        bridged = ch
                        ch.trySend(delta)
                        val speak = startSpeakTurn(
                            turnId = turnId,
                            textFlow = flow { for (item in ch) emit(item) },
                            allowHandsFree = settings?.voiceHandsFree ?: allowHandsFree,
                            preferFallback = preferFallback,
                        )
                        speak.invokeOnCompletion {
                            ch.close()
                            myJob?.cancel()
                        }
                    } else {
                        bridged.trySend(delta)
                    }
                }
                if (bridged == null) {
                    if (pendingVoiceTurnId == turnId) {
                        pendingVoiceTurnId = null
                        pendingReplyTurnId = null
                        if (pendingReplyJob === myJob) pendingReplyJob = null
                        if (_phase.value == VoicePhase.Thinking) {
                            finishNonSpeakingTurn(_talkMode.value)
                        }
                    }
                } else {
                    bridged.close()
                }
            } catch (e: CancellationException) {
                bridged?.close()
                throw e
            } finally {
                if (pendingReplyJob === myJob) {
                    pendingReplyJob = null
                    if (pendingReplyTurnId == turnId) pendingReplyTurnId = null
                }
            }
        }
    }

    private fun speakNotice(mySession: Long, text: String, preferFallback: Boolean) {
        if (sessionId != mySession || !inForeground) return
        startSpeakTurn(turnId = -1L, textFlow = flowOf(text), allowHandsFree = false, preferFallback = preferFallback)
    }

    private fun startSpeakTurn(
        turnId: Long,
        textFlow: Flow<String>,
        allowHandsFree: Boolean,
        preferFallback: Boolean = false,
        maxSentences: Int = if (_talkMode.value) TALK_MAX_SENTENCES else SINGLE_MAX_SENTENCES,
        maxSeconds: Float = if (_talkMode.value) TALK_MAX_SECONDS else SINGLE_MAX_SECONDS,
        allowBargeIn: Boolean = true,
    ): Job {
        stopListeningNow()
        val prevSpeak = speakJob
        val prevBarge = bargeInMonitorJob
        val mySession = ++sessionId
        val isReadAloud = !allowBargeIn
        readingAloudSession = if (isReadAloud) mySession else -1L
        _readingAloud.value = isReadAloud
        val job = scope.launch {
            var playWatcherJob: Job? = null
            var levelWatcherJob: Job? = null
            try {
                prevBarge?.cancel()
                prevSpeak?.cancelAndJoin()
                ensureModelObserver()
                if (sessionId != mySession || !inForeground) return@launch

                var gotText = false
                var firstTextMs = -1L
                var firstAudioLogged = false
                fun logFirstAudio() {
                    if (firstAudioLogged || firstTextMs < 0) return
                    firstAudioLogged = true
                    timingLog?.invoke("tts firstText→firstAudio=${clockMs() - firstTextMs}ms")
                }
                val trackedFlow = textFlow.onEach { delta ->
                    if (!gotText && delta.isNotEmpty() && sessionId == mySession) {
                        gotText = true
                        firstTextMs = clockMs()
                        thinkingTimeoutJob?.cancel()
                        thinkingTimeoutJob = null
                        _phase.value = VoicePhase.Speaking
                    }
                }

                val settings = host?.currentSettings() ?: LauncherSettings()

                val pocketReadyDir = if (preferFallback) null else models.ready(VoiceModelId.TTS_POCKET_EN)
                if (pocketReadyDir != null) {
                    val speechPlayer = ensurePlayer(
                        pocketReadyDir,
                        settings.voiceSpeakerId,
                        settings.voiceSpeed,
                        VoicePacing.fromName(settings.voicePacing).gapMs,
                    )
                    levelWatcherJob = launch {
                        speechPlayer.level.collect { _outputLevel.value = it }
                    }
                    playWatcherJob = launch {
                        speechPlayer.playing.collect { playing ->
                            if (playing && sessionId == mySession && inForeground) {
                                logFirstAudio()
                                ttsPlaying = true
                                if (allowBargeIn) startBargeInMonitor(mySession)
                            } else {
                                if (ttsPlaying) {
                                    ttsPlaying = false
                                    lastTtsStoppedAtMs = uptimeMs()
                                }
                                bargeInMonitorJob?.cancel()
                                bargeInMonitorJob = null
                            }
                        }
                    }
                    val result = speechPlayer.speakStreaming(
                        trackedFlow,
                        maxSentences = maxSentences,
                        maxSeconds = maxSeconds,
                    )
                    playWatcherJob.cancel()
                    levelWatcherJob.cancel()
                    _outputLevel.value = 0f
                    if (ttsPlaying || result.spoke) {
                        ttsPlaying = false
                        lastTtsStoppedAtMs = uptimeMs()
                    }
                    bargeInMonitorJob?.cancel()
                    bargeInMonitorJob = null
                    if (sessionId != mySession) return@launch
                    if (result.moreOnScreen && turnId > 0L) host?.markMoreOnScreen(turnId)
                    if (result.error != null) {
                        if (result.error is TtsModelException) releasePocket()
                        _message.value = result.error.message
                    }
                    finishSpeaking(mySession, gotText, allowHandsFree)
                } else {
                    val sb = StringBuilder()
                    trackedFlow.collect { sb.append(it) }
                    if (sessionId != mySession) return@launch
                    val full = sb.toString().trim()
                    if (full.isEmpty()) {
                        finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                        return@launch
                    }
                    val sentences = SpeechText.sentences(full)
                    if (sentences.isEmpty()) {
                        finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                        return@launch
                    }
                    val toSpeak = sentences.take(maxSentences).joinToString(" ")
                    val moreOnScreen = sentences.size > maxSentences
                    playWatcherJob = launch {
                        fallback.state.map { it.speaking }.distinctUntilChanged().collect { playing ->
                            if (playing && sessionId == mySession && inForeground) {
                                logFirstAudio()
                                ttsPlaying = true
                                if (allowBargeIn) startBargeInMonitor(mySession)
                            } else {
                                if (ttsPlaying) {
                                    ttsPlaying = false
                                    lastTtsStoppedAtMs = uptimeMs()
                                }
                                bargeInMonitorJob?.cancel()
                                bargeInMonitorJob = null
                            }
                        }
                    }
                    val done = CompletableDeferred<String?>()
                    fallback.speak(toSpeak) { err -> done.complete(err) }
                    val err = done.await()
                    playWatcherJob.cancel()
                    if (ttsPlaying) {
                        ttsPlaying = false
                        lastTtsStoppedAtMs = uptimeMs()
                    }
                    bargeInMonitorJob?.cancel()
                    bargeInMonitorJob = null
                    if (sessionId != mySession) return@launch
                    if (moreOnScreen && turnId > 0L) host?.markMoreOnScreen(turnId)
                    if (err != null) {
                        _message.value = err
                        finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                        return@launch
                    }
                    finishSpeaking(mySession, gotText = true, allowHandsFree = allowHandsFree)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                if (ttsPlaying) {
                    ttsPlaying = false
                    lastTtsStoppedAtMs = uptimeMs()
                }
                bargeInMonitorJob?.cancel()
                bargeInMonitorJob = null
                if (sessionId == mySession) {
                    _talkMode.value = false
                    _phase.value = VoicePhase.Idle
                    _message.value = t.message?.takeIf { it.isNotBlank() } ?: "Speech playback failed"
                }
            } finally {
                playWatcherJob?.cancel()
                levelWatcherJob?.cancel()
                _outputLevel.value = 0f
                if (ttsPlaying) {
                    ttsPlaying = false
                    lastTtsStoppedAtMs = uptimeMs()
                }
                if (readingAloudSession == mySession) {
                    readingAloudSession = -1L
                    _readingAloud.value = false
                }
            }
        }
        speakJob = job
        return job
    }

    private fun finishSpeaking(mySession: Long, gotText: Boolean, allowHandsFree: Boolean) {
        if (sessionId != mySession) return
        val isReadingAloud = readingAloudSession == mySession
        if (isReadingAloud) {
            readingAloudSession = -1L
            _readingAloud.value = false
        }
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (!isReadingAloud && _talkMode.value && inForeground) {
            launchListen(ListenMode.TALK, timeoutMs = talkSilenceTimeoutMs)
        } else if (!isReadingAloud && gotText && allowHandsFree && inForeground && host?.currentSettings()?.voiceHandsFree == true) {
            launchListen(ListenMode.TAP, timeoutMs = handsFreeTimeoutMs)
        } else {
            _phase.value = VoicePhase.Idle
        }
    }

    private fun frameRms(frame: FloatArray): Float {
        if (frame.isEmpty()) return 0f
        var sum = 0.0
        for (x in frame) sum += x * x
        return kotlin.math.sqrt(sum / frame.size).toFloat()
    }

    private fun startBargeInMonitor(mySession: Long) {
        if (!inForeground || !hasMicPermission()) return
        val prevBarge = bargeInMonitorJob
        bargeInMonitorJob = scope.launch {
            prevBarge?.cancelAndJoin()
            val vadDir = models.ready(VoiceModelId.VAD) ?: return@launch
            val vad = try {
                ensureVad(vadDir)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@launch
            }
            // No volume boost or noise suppression here: the gate compares the mic level with the assistant's own
            // output level, and automatic gain would change it underneath the comparison.
            val mic = micFactory(true, false)
            val monitorStartedMs = clockMs()
            val gate = BargeInGate()
            val monitorFlow = flow {
                vadMutex.withLock {
                    mic.frames().collect { frame ->
                        if (sessionId != mySession || !inForeground || _phase.value != VoicePhase.Speaking) {
                            throw StopCapture()
                        }
                        val elapsed = clockMs() - monitorStartedMs
                        val micRms = frameRms(frame)
                        val outLevel = player?.outputPeak ?: 0f
                        val interrupt = gate.onFrame(elapsed, vad.accept(frame), micRms, outLevel)
                        if (interrupt) {
                            // One debug-build line per interruption, useful if the gate ever needs retuning.
                            timingLog?.invoke("barge trigger t=${elapsed}ms micRms=${"%.3f".format(micRms)} ttsOutputLevel=${"%.3f".format(outLevel)}")
                            emit(Unit)
                            throw StopCapture()
                        }
                    }
                }
            }.flowOn(vadDispatcher)
            try {
                monitorFlow.collect {
                    if (sessionId == mySession && inForeground && _phase.value == VoicePhase.Speaking) {
                        bargeIn()
                    }
                }
            } catch (_: StopCapture) {
            } catch (_: MicException) {
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    private fun ensureModelObserver() {
        if (modelObserverJob != null) return
        modelObserverJob = scope.launch {
            launch {
                models.state(VoiceModelId.VAD).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (cachedVadDir != null && desired != cachedVadDir) {
                        releaseVad()
                    }
                }
            }
            for (id in listOf(VoiceModelId.ASR_WHISPER_BASE, VoiceModelId.ASR_WHISPER_SMALL)) {
                launch {
                    models.state(id).drop(1).collect {
                        val desired = models.ready(VoiceModelId.ASR_WHISPER_SMALL)
                            ?: models.ready(VoiceModelId.ASR_WHISPER_BASE)
                        if (sttDir != null && desired != sttDir) {
                            releaseStt()
                        }
                    }
                }
            }
            launch {
                models.state(VoiceModelId.TTS_POCKET_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (pocketDir != null && desired != pocketDir) {
                        if (_phase.value == VoicePhase.Speaking) stopSpeakingNow()
                        releasePocket()
                    }
                }
            }
        }
    }

    private suspend fun ensureVad(dir: File): VadEngine = withContext(vadDispatcher) {
        vadMutex.withLock {
            val cur = cachedVad
            if (cur != null && cachedVadDir == dir) return@withLock cur
            releaseVadLocked()
            vadFactory(dir).also {
                cachedVad = it
                cachedVadDir = dir
            }
        }
    }

    private suspend fun releaseVad() {
        withContext(vadDispatcher) {
            vadMutex.withLock { releaseVadLocked() }
        }
    }

    private fun releaseVadLocked() {
        val old = cachedVad
        cachedVad = null
        cachedVadDir = null
        try { (old as? AutoCloseable)?.close() } catch (_: Throwable) {}
    }

    private suspend fun ensureStt(): SpeechToText? {
        val hindi = host?.currentSettings()?.voiceHindi ?: false
        val dir = (if (hindi) models.ready(VoiceModelId.ASR_WHISPER_SMALL) else null)
            ?: models.ready(VoiceModelId.ASR_WHISPER_BASE)
            ?: run {
                releaseStt()
                return null
            }
        val cur = stt
        if (cur != null && sttDir == dir && sttEnglishOnly == !hindi && isSttUsable(cur)) return cur
        releaseStt()
        return sttFactory(dir, !hindi).also {
            stt = it
            sttDir = dir
            sttEnglishOnly = !hindi
        }
    }

    private fun isSttUsable(engine: SpeechToText): Boolean =
        (engine as? WhisperStt)?.isUsable ?: true

    private suspend fun releaseStt() {
        val old = stt
        stt = null
        sttDir = null
        (old as? WhisperStt)?.release()
    }

    /**
     * Speak a short fixed sample through the voice, speed and pacing in [settings] so Settings can audition a
     * choice without running a real turn. The caller passes the settings because no chat host is attached while
     * Settings is open (HomeScreen detaches it), so reading them through the host would play the defaults.
     * No-op (returns) when the Pocket model is not downloaded.
     */
    suspend fun previewVoice(settings: LauncherSettings) {
        val dir = models.ready(VoiceModelId.TTS_POCKET_EN) ?: return
        val speechPlayer = ensurePlayer(dir, settings.voiceSpeakerId, settings.voiceSpeed, VoicePacing.fromName(settings.voicePacing).gapMs)
        speechPlayer.speakStreaming(flowOf(VOICE_PREVIEW_SAMPLE), maxSentences = 4, maxSeconds = 12f)
    }

    /**
     * The English voice engine for [pocketReadyDir]: reuses the loaded one and only switches voice or speed in
     * place; builds a new engine when the model directory changes or the old one failed for good.
     */
    private fun ensurePocket(pocketReadyDir: File, speakerId: Int, speed: Float): TtsEngine {
        val engine = pocket
        val modelChanged = pocketDir != pocketReadyDir || (engine as? PocketTts)?.isUsable == false
        val voiceChanged = pocketSpeakerId != speakerId || pocketSpeed != speed
        if (modelChanged || (voiceChanged && engine !is PocketTts)) {
            val old = pocket
            pocket = pocketFactory(pocketReadyDir, speakerId, speed)
            pocketDir = pocketReadyDir
            pocketSpeakerId = speakerId
            pocketSpeed = speed
            if (old is PocketTts) scope.launch { old.release() }
        } else if (voiceChanged && engine is PocketTts) {
            // Same model, different voice or speed: reuse the loaded model. Rebuilding the engine would reload
            // the model and delay the next reply.
            engine.configure(speakerId, speed)
            pocketSpeakerId = speakerId
            pocketSpeed = speed
        }
        return checkNotNull(pocket)
    }

    /**
     * Loads the voice model in the background while the user is still talking, so the first reply is not
     * delayed by a model load. Best effort and idempotent.
     */
    private fun prewarmSpeech() {
        scope.launch {
            val dir = models.ready(VoiceModelId.TTS_POCKET_EN) ?: return@launch
            val s = host?.currentSettings() ?: LauncherSettings()
            (ensurePocket(dir, s.voiceSpeakerId, s.voiceSpeed) as? PocketTts)?.warmUp()
        }
    }

    private fun ensurePlayer(pocketReadyDir: File, speakerId: Int, speed: Float, gapMs: Int): SpeechPlayer {
        ensurePocket(pocketReadyDir, speakerId, speed)
        if (systemTtsSpeed != speed) {
            val oldSys = systemTts
            systemTts = null
            systemTtsSpeed = speed
            if (oldSys is SystemTts) scope.launch { oldSys.release() }
        }
        val existing = player
        // The gap is a SpeechPlayer construction param, so a pacing change rebuilds the player (the shared
        // sink and the injected audio dispatcher are kept, so nothing native leaks).
        if (existing != null && playerGapMs == gapMs) return existing
        val audioSink = sink ?: audioSinkFactory().also { sink = it }
        playerGapMs = gapMs
        return SpeechPlayer(
            engines = { lang ->
                when (lang) {
                    SpeechLang.EN -> pocket ?: pocketFactory(pocketReadyDir, pocketSpeakerId, pocketSpeed).also {
                        pocket = it
                        pocketDir = pocketReadyDir
                    }
                    SpeechLang.HI -> systemTts ?: systemTtsFactory(systemTtsSpeed).also { systemTts = it }
                }
            },
            sink = audioSink,
            gapMs = gapMs,
            synthDispatcher = synthDispatcher,
            customAudioDispatcher = audioDispatcher,
        ).also { player = it }
    }

    private fun releasePocket() {
        val old = pocket
        pocket = null
        pocketDir = null
        if (old is PocketTts) scope.launch { old.release() }
    }

    private fun stopListeningNow() {
        sessionId++
        activeListenMode = null
        holdEndSignal = null
        usingFallback = false
        fallbackTimeoutJob?.cancel()
        fallbackTimeoutJob = null
        listenJob?.cancel()
        listenJob = null
        fallback.stopListening()
        _partial.value = ""
        _level.value = 0f
        if (_phase.value == VoicePhase.Listening) _phase.value = VoicePhase.Idle
    }

    private fun stopSpeakingNow(clearReadingAloud: Boolean = true) {
        sessionId++
        if (clearReadingAloud) {
            readingAloudSession = -1L
            _readingAloud.value = false
        }
        if (ttsPlaying) {
            ttsPlaying = false
            lastTtsStoppedAtMs = uptimeMs()
        }
        bargeInMonitorJob?.cancel()
        bargeInMonitorJob = null
        speakJob?.cancel()
        speakJob = null
        player?.stop()
        fallback.stopSpeaking()
        _outputLevel.value = 0f
        if (_phase.value == VoicePhase.Speaking) _phase.value = VoicePhase.Idle
    }

    private fun stopAll(
        clearPendingTurn: Boolean,
        clearPendingPerm: Boolean,
        clearTalkMode: Boolean = true,
    ) {
        sessionId++
        readingAloudSession = -1L
        _readingAloud.value = false
        consecutiveEmptyTranscripts = 0
        thinkingTimeoutJob?.cancel()
        thinkingTimeoutJob = null
        if (clearTalkMode) _talkMode.value = false
        if (clearPendingTurn) clearPendingVoiceTurn()
        if (clearPendingPerm) {
            pendingPermMode = null
            pendingResumeMode = null
            pendingPermGrantedAtMs = Long.MIN_VALUE
        }
        if (ttsPlaying) {
            ttsPlaying = false
            lastTtsStoppedAtMs = uptimeMs()
        }
        activeListenMode = null
        holdEndSignal = null
        usingFallback = false
        fallbackTimeoutJob?.cancel()
        fallbackTimeoutJob = null
        listenJob?.cancel()
        listenJob = null
        bargeInMonitorJob?.cancel()
        bargeInMonitorJob = null
        speakJob?.cancel()
        speakJob = null
        fallback.stopListening()
        fallback.stopSpeaking()
        player?.stop()
        _partial.value = ""
        _level.value = 0f
        _outputLevel.value = 0f
        _phase.value = VoicePhase.Idle
    }

    fun shutdown() {
        stopAll(clearPendingTurn = true, clearPendingPerm = true)
        modelObserverJob?.cancel()
        modelObserverJob = null
        hostTurnsJob?.cancel()
        hostTurnsJob = null
        val oldStt = stt
        val oldPocket = pocket
        val oldSys = systemTts
        stt = null
        sttDir = null
        pocket = null
        pocketDir = null
        systemTts = null
        player?.release()
        player = null
        sink = null
        fallback.shutdown()
        scope.launch {
            releaseVad()
            (oldStt as? WhisperStt)?.release()
            (oldPocket as? PocketTts)?.release()
            (oldSys as? SystemTts)?.release()
        }
    }

    companion object {
        const val HANDS_FREE_TIMEOUT_MS = 6_000L
        const val NO_SPEECH_TIMEOUT_MS = 7_000L
        const val TALK_SILENCE_TIMEOUT_MS = 20_000L
        const val THINKING_TIMEOUT_MS = 120_000L
        const val MAX_EMPTY_TALK_TRANSCRIPTS = 3
        const val VOICE_PREVIEW_SAMPLE = "Here's how I'll sound. I'll pause between sentences, like this."
        const val SINGLE_MAX_SENTENCES = 4
        const val SINGLE_MAX_SECONDS = 30f
        const val TALK_MAX_SENTENCES = 6
        const val TALK_MAX_SECONDS = 45f
        const val PENDING_PERM_TIMEOUT_MS = 10_000L
        const val TTS_CONFIRM_COOLDOWN_MS = 1_000L
        const val TAP_REQUIRED_SPEECH = "This one needs a tap."
        const val TAP_CARD_MESSAGE = "Tap the card"
        const val SAY_AGAIN_MESSAGE = "Say that again"
    }
}
