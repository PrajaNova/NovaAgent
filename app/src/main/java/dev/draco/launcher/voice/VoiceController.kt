package dev.draco.launcher.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.ui.home.PERMISSION_ARM_MS
import dev.draco.launcher.ui.home.permissionClockMs
import dev.draco.launcher.voice.asr.LiveTranscriber
import dev.draco.launcher.voice.asr.SpeechToText
import dev.draco.launcher.voice.asr.WhisperStt
import dev.draco.launcher.voice.audio.MicCapture
import dev.draco.launcher.voice.audio.MicException
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.VoiceModelStore
import dev.draco.launcher.voice.tts.AudioSink
import dev.draco.launcher.voice.tts.AudioTrackSink
import dev.draco.launcher.voice.tts.KokoroTts
import dev.draco.launcher.voice.tts.SherpaTtsEngine
import dev.draco.launcher.voice.tts.SpeechLang
import dev.draco.launcher.voice.tts.SpeechPlayer
import dev.draco.launcher.voice.tts.SystemTts
import dev.draco.launcher.voice.tts.TtsEngine
import dev.draco.launcher.voice.tts.TtsException
import dev.draco.launcher.voice.tts.TtsModelException
import dev.draco.launcher.voice.vad.DetectorEvent
import dev.draco.launcher.voice.vad.SileroVad
import dev.draco.launcher.voice.vad.SpeechDetector
import dev.draco.launcher.voice.vad.VadEngine
import java.io.File
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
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

    data class Permission(
        override val turnId: Long,
        override val cardId: String,
        override val shownAtMs: Long,
        val risky: Boolean,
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
    fun denyPermissionFromVoice(turnId: Long, expectedCardId: String): Boolean
    fun markMoreOnScreen(turnId: Long)
}

enum class SpokenDecision { YES, NO }

/** Whole-utterance matcher for spoken confirmation and cancellation in English and Hindi. */
object SpokenConfirm {
    private val EDGE_PUNCT = Regex("""^[\s.,!?।॥"'`]+|[\s.,!?।॥"'`]+$""")
    private val WHITESPACE = Regex("""\s+""")

    private val YES_PHRASES = setOf(
        "yes", "yeah", "yes do it", "do it", "confirm",
        "haan", "ha", "haan karo", "ha karo",
        "हाँ", "हां", "हाँ करो", "हां करो",
    )

    private val NO_PHRASES = setOf(
        "no", "nope", "cancel", "stop", "deny",
        "nahi", "nahin", "na", "mat karo",
        "नहीं", "नही", "ना", "मत करो",
    )

    fun parse(transcript: String): SpokenDecision? {
        val norm = transcript
            .replace(EDGE_PUNCT, "")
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

/**
 * Coordinates on-device VAD/Whisper listening, spoken confirmation safety checks, streamed TTS
 * playback, barge-in, hands-free loop, and fallback to [SystemVoiceFallback] when models are absent.
 *
 * All native models and audio objects are created lazily on first voice use so startup stays instant.
 */
class VoiceController internal constructor(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    initialHost: VoiceChatHost? = null,
    private val vadFactory: (File) -> VadEngine,
    private val sttFactory: (File) -> SpeechToText,
    private val kokoroFactory: (File) -> TtsEngine,
    private val systemTtsFactory: () -> TtsEngine,
    private val audioSinkFactory: () -> AudioSink,
    private val micFrames: () -> Flow<FloatArray>,
    private val fallback: VoiceFallback,
    private val hasMicPermission: () -> Boolean,
    private val requestMicPermission: () -> Unit,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val synthDispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val audioDispatcher: CoroutineDispatcher? = null,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val handsFreeTimeoutMs: Long = HANDS_FREE_TIMEOUT_MS,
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
    ) : this(
        models = models,
        scope = scope,
        initialHost = null,
        vadFactory = { dir -> SileroVad(dir) },
        sttFactory = { dir -> WhisperStt(dir) },
        kokoroFactory = { dir -> KokoroTts(dir) },
        systemTtsFactory = { SystemTts(context.applicationContext) },
        audioSinkFactory = { AudioTrackSink(context.applicationContext) },
        micFrames = { MicCapture(context.applicationContext).frames() },
        fallback = SystemVoiceFallback(context.applicationContext),
        hasMicPermission = hasMicPermission,
        requestMicPermission = requestMicPermission,
    )

    private enum class ListenMode { TAP, HOLD }
    private class StopCapture : CancellationException("stop capture")

    private val _phase = MutableStateFlow(VoicePhase.Idle)
    val phase: StateFlow<VoicePhase> = _phase.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val _level = MutableStateFlow(0f)
    val level: StateFlow<Float> = _level.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private var host: VoiceChatHost? = initialHost
    private var hostTurnsJob: Job? = null
    private var permissionRequester: (() -> Unit)? = null

    private var inForeground = true
    private var pendingPermMode: ListenMode? = null
    private var activeListenMode: ListenMode? = null
    private var holdEndSignal: CompletableDeferred<Unit>? = null

    private var sessionId = 0L
    private var listenJob: Job? = null
    private var speakJob: Job? = null
    private var bargeInMonitorJob: Job? = null

    private var stt: SpeechToText? = null
    private var sttDir: File? = null
    private var kokoro: TtsEngine? = null
    private var kokoroDir: File? = null
    private var systemTts: TtsEngine? = null
    private var sink: AudioSink? = null
    private var player: SpeechPlayer? = null
    private var modelObserverJob: Job? = null
    private var downloadHintShown = false
    private var pendingVoiceTurnId: Long? = null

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
        stopAll(clearPendingTurn = true)
    }

    fun clearMessage() {
        _message.value = null
    }

    fun tapMic() {
        if (!inForeground) return
        when (_phase.value) {
            VoicePhase.Speaking -> bargeIn()
            VoicePhase.Listening -> stopListeningNow()
            VoicePhase.Thinking -> {
                pendingVoiceTurnId = null
                startWithPermissionCheck(ListenMode.TAP)
            }
            VoicePhase.Idle -> startWithPermissionCheck(ListenMode.TAP)
        }
    }

    fun holdStart() {
        if (!inForeground) return
        if (_phase.value == VoicePhase.Speaking) stopSpeakingNow()
        if (_phase.value == VoicePhase.Thinking) pendingVoiceTurnId = null
        if (_phase.value == VoicePhase.Listening) return
        startWithPermissionCheck(ListenMode.HOLD)
    }

    fun holdEnd() {
        if (_phase.value == VoicePhase.Listening && activeListenMode == ListenMode.HOLD) {
            holdEndSignal?.complete(Unit)
        }
    }

    fun bargeIn() {
        if (_phase.value != VoicePhase.Speaking) return
        stopSpeakingNow()
        if (inForeground) startWithPermissionCheck(ListenMode.TAP)
    }

    fun onMicPermissionResult(granted: Boolean) {
        val mode = pendingPermMode
        pendingPermMode = null
        if (!granted) {
            _message.value = "Microphone permission denied"
            _phase.value = VoicePhase.Idle
            return
        }
        if (mode != null && inForeground) {
            launchListen(mode, timeoutMs = null)
        }
    }

    fun onAppBackground() {
        inForeground = false
        pendingPermMode = null
        stopAll(clearPendingTurn = true)
    }

    fun onAppForeground() {
        inForeground = true
    }

    /** Stops any active listening or speaking without leaving the foreground. */
    fun stop() {
        stopAll(clearPendingTurn = true)
    }

    private fun startCollectingTurns(chatHost: VoiceChatHost) {
        hostTurnsJob = scope.launch {
            chatHost.speechTurns.collect { ev ->
                val settings = chatHost.currentSettings()
                val isTargetVoiceTurn = ev.fromVoice && pendingVoiceTurnId == ev.turnId && settings.voiceReply
                val shouldSpeak = isTargetVoiceTurn || (!ev.fromVoice && settings.voiceAlwaysSpeak)
                if (!shouldSpeak || !inForeground) return@collect
                if (isTargetVoiceTurn) pendingVoiceTurnId = null
                val flow = chatHost.speechFlowFor(ev.turnId) ?: return@collect
                startSpeakTurn(ev.turnId, flow, allowHandsFree = ev.fromVoice && settings.voiceHandsFree)
            }
        }
    }

    private fun startWithPermissionCheck(mode: ListenMode) {
        if (!hasMicPermission()) {
            pendingPermMode = mode
            (permissionRequester ?: requestMicPermission).invoke()
            return
        }
        launchListen(mode, timeoutMs = null)
    }

    private fun launchListen(mode: ListenMode, timeoutMs: Long?) {
        stopSpeakingNow()
        val prevListen = listenJob
        val mySession = ++sessionId
        activeListenMode = mode
        val holdSignal = if (mode == ListenMode.HOLD) CompletableDeferred<Unit>() else null
        holdEndSignal = holdSignal
        _partial.value = ""
        _level.value = 0f
        _message.value = null
        _phase.value = VoicePhase.Listening

        listenJob = scope.launch {
            prevListen?.cancelAndJoin()
            ensureModelObserver()
            val vadDir = models.ready(VoiceModelId.VAD)
            val currentStt = ensureStt()
            if (vadDir == null || currentStt == null) {
                runFallbackListen(mySession)
                return@launch
            }
            val vad = try {
                vadFactory(vadDir)
            } catch (_: Throwable) {
                runFallbackListen(mySession)
                return@launch
            }
            try {
                runOnDeviceListen(mySession, vad, currentStt, holdSignal, timeoutMs)
            } finally {
                try { (vad as? AutoCloseable)?.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun runFallbackListen(mySession: Long) {
        if (sessionId != mySession || !inForeground) return
        if (!downloadHintShown) {
            downloadHintShown = true
            _message.value = "Download better voice in Settings"
        }
        val startCard = host?.visibleVoiceCard()
        fallback.startListening(
            onPartial = { text ->
                if (sessionId == mySession) _partial.value = text
            },
            onResult = { text ->
                scope.launch {
                    if (sessionId != mySession) return@launch
                    _partial.value = ""
                    handleTranscript(mySession, text, startCard, usedFallback = true)
                }
            },
            onError = { err ->
                if (sessionId == mySession) {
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
        vad: VadEngine,
        currentStt: SpeechToText,
        holdSignal: CompletableDeferred<Unit>?,
        timeoutMs: Long?,
    ) {
        val detector = SpeechDetector(vad)
        val transcriber = LiveTranscriber(currentStt, scope, clockMs = clockMs)
        var speechStarted = false
        var inHangover = false
        var lastSpeechSamples = 0
        var startCard: VisibleVoiceCard? = null
        var endAudio: FloatArray? = null
        var endedByVad = false
        var endedInHangover = false
        var holdEnded = false
        var partialJob: Job? = null
        var timeoutJob: Job? = null

        try {
            coroutineScope {
                val captureJob = launch {
                    micFrames().collect { frame ->
                        if (sessionId != mySession || !inForeground) throw StopCapture()
                        val events = detector.feed(frame)
                        val endsOrEntersHangover = events.any {
                            it is DetectorEvent.SpeechEnd || it is DetectorEvent.SpeechEnding
                        }
                        for (ev in events) {
                            when (ev) {
                                is DetectorEvent.Level -> {
                                    _level.value = ev.rms
                                    if (speechStarted && !endsOrEntersHangover && detector.currentSpeechSamples > 0) {
                                        lastSpeechSamples = detector.currentSpeechSamples
                                    }
                                    if (speechStarted && !endsOrEntersHangover && !inHangover && transcriber.canSchedulePartial()) {
                                        transcriber.onAudio(detector.currentAudio())
                                    }
                                }
                                DetectorEvent.SpeechStart -> {
                                    timeoutJob?.cancel()
                                    speechStarted = true
                                    inHangover = false
                                    startCard = host?.visibleVoiceCard()
                                    lastSpeechSamples = detector.currentSpeechSamples
                                    if (partialJob == null) {
                                        partialJob = launch {
                                            transcriber.partial.collect { _partial.value = it }
                                        }
                                    }
                                    if (transcriber.canSchedulePartial()) {
                                        transcriber.onAudio(detector.currentAudio())
                                    }
                                }
                                DetectorEvent.SpeechEnding -> {
                                    inHangover = true
                                    transcriber.onSpeechEnding()
                                }
                                DetectorEvent.SpeechResumed -> {
                                    inHangover = false
                                    transcriber.onSpeechResumed()
                                    if (detector.currentSpeechSamples > 0) {
                                        lastSpeechSamples = detector.currentSpeechSamples
                                    }
                                    if (transcriber.canSchedulePartial()) {
                                        transcriber.onAudio(detector.currentAudio())
                                    }
                                }
                                is DetectorEvent.SpeechEnd -> {
                                    endAudio = ev.audio
                                    endedByVad = true
                                    endedInHangover = inHangover
                                    throw StopCapture()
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
                            if (!speechStarted && sessionId == mySession) {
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
            holdEnded && speechStarted -> detector.currentAudio()
            else -> null
        }

        if (finishAudio == null || finishAudio.isEmpty()) {
            _partial.value = ""
            _phase.value = VoicePhase.Idle
            return
        }

        val transcript = try {
            transcriber.finish(finishAudio)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!isSttUsable(currentStt)) releaseStt()
            if (sessionId == mySession) {
                _partial.value = ""
                _phase.value = VoicePhase.Idle
                _message.value = e.message ?: "Speech recognition failed"
            }
            return
        }

        if (sessionId != mySession || !inForeground) return
        _partial.value = ""
        handleTranscript(mySession, transcript.text, startCard, usedFallback = false)
    }

    private fun handleTranscript(
        mySession: Long,
        rawText: String,
        startCard: VisibleVoiceCard?,
        usedFallback: Boolean,
    ) {
        if (sessionId != mySession || !inForeground) return
        val text = rawText.trim()
        if (text.isEmpty()) {
            _message.value = "Didn't catch that"
            _phase.value = VoicePhase.Idle
            return
        }

        val chatHost = host ?: run {
            _phase.value = VoicePhase.Idle
            return
        }
        val endCard = chatHost.visibleVoiceCard()

        if (startCard != null || endCard != null) {
            val sameCard = startCard != null && endCard != null && startCard.cardId == endCard.cardId
            if (!sameCard) {
                // Card changed or appeared mid-utterance: never approve or submit.
                _phase.value = VoicePhase.Idle
                return
            }
            val decision = SpokenConfirm.parse(text)
            when (decision) {
                SpokenDecision.YES -> {
                    when (endCard) {
                        is VisibleVoiceCard.Confirm -> {
                            if (!endCard.voiceConfirmable) {
                                speakNotice(mySession, TAP_REQUIRED_SPEECH, usedFallback)
                                return
                            }
                            if (uptimeMs() - endCard.shownAtMs < PERMISSION_ARM_MS) {
                                _phase.value = VoicePhase.Idle
                                return
                            }
                            if (chatHost.confirmFromVoice(endCard.turnId, endCard.cardId)) {
                                if (chatHost.currentSettings().voiceReply) {
                                    pendingVoiceTurnId = endCard.turnId
                                }
                                _phase.value = VoicePhase.Idle
                            } else {
                                _phase.value = VoicePhase.Idle
                            }
                        }
                        is VisibleVoiceCard.Permission,
                        is VisibleVoiceCard.Other,
                        -> speakNotice(mySession, TAP_REQUIRED_SPEECH, usedFallback)
                    }
                }
                SpokenDecision.NO -> {
                    when (endCard) {
                        is VisibleVoiceCard.Permission -> chatHost.denyPermissionFromVoice(endCard.turnId, endCard.cardId)
                        is VisibleVoiceCard.Confirm,
                        is VisibleVoiceCard.Other,
                        -> chatHost.cancelFromVoice(endCard.turnId, endCard.cardId)
                    }
                    _phase.value = VoicePhase.Idle
                }
                null -> {
                    // Ambiguous speech while a card is visible: take no action.
                    _phase.value = VoicePhase.Idle
                }
            }
            return
        }

        _phase.value = VoicePhase.Thinking
        val turnId = chatHost.submitFromVoice(text)
        if (turnId == null) {
            _phase.value = VoicePhase.Idle
            return
        }
        if (chatHost.currentSettings().voiceReply) {
            pendingVoiceTurnId = turnId
            val flow = chatHost.speechFlowFor(turnId)
            if (flow != null) {
                pendingVoiceTurnId = null
                startSpeakTurn(turnId, flow, allowHandsFree = chatHost.currentSettings().voiceHandsFree, preferFallback = usedFallback)
            }
        } else {
            _phase.value = VoicePhase.Idle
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
    ) {
        val prevSpeak = speakJob
        val prevBarge = bargeInMonitorJob
        val mySession = ++sessionId
        speakJob = scope.launch {
            prevBarge?.cancel()
            prevSpeak?.cancelAndJoin()
            ensureModelObserver()
            if (sessionId != mySession || !inForeground) return@launch

            var gotText = false
            val trackedFlow = textFlow.onEach { delta ->
                if (!gotText && delta.isNotEmpty() && sessionId == mySession) {
                    gotText = true
                    _phase.value = VoicePhase.Speaking
                    startBargeInMonitor(mySession)
                }
            }

            val kokoroReadyDir = if (preferFallback) null else models.ready(VoiceModelId.TTS_KOKORO_EN)
            if (kokoroReadyDir != null) {
                val speechPlayer = ensurePlayer(kokoroReadyDir)
                val result = try {
                    speechPlayer.speakStreaming(trackedFlow)
                } catch (e: CancellationException) {
                    throw e
                }
                bargeInMonitorJob?.cancel()
                bargeInMonitorJob = null
                if (sessionId != mySession) return@launch
                if (result.moreOnScreen && turnId > 0L) host?.markMoreOnScreen(turnId)
                if (result.error != null) {
                    if (result.error is TtsModelException) releaseKokoro()
                    _message.value = result.error.message
                }
                finishSpeaking(mySession, gotText, allowHandsFree)
            } else {
                val sb = StringBuilder()
                trackedFlow.collect { sb.append(it) }
                bargeInMonitorJob?.cancel()
                bargeInMonitorJob = null
                if (sessionId != mySession) return@launch
                val full = sb.toString().trim()
                if (full.isEmpty()) {
                    _phase.value = VoicePhase.Idle
                    return@launch
                }
                val done = CompletableDeferred<Unit>()
                fallback.speak(full) { done.complete(Unit) }
                done.await()
                if (sessionId != mySession) return@launch
                finishSpeaking(mySession, gotText = true, allowHandsFree = allowHandsFree)
            }
        }
    }

    private fun finishSpeaking(mySession: Long, gotText: Boolean, allowHandsFree: Boolean) {
        if (sessionId != mySession) return
        if (gotText && allowHandsFree && inForeground && host?.currentSettings()?.voiceHandsFree == true) {
            launchListen(ListenMode.TAP, timeoutMs = handsFreeTimeoutMs)
        } else {
            _phase.value = VoicePhase.Idle
        }
    }

    private fun startBargeInMonitor(mySession: Long) {
        if (!inForeground || !hasMicPermission()) return
        bargeInMonitorJob?.cancel()
        bargeInMonitorJob = scope.launch {
            val vadDir = models.ready(VoiceModelId.VAD) ?: return@launch
            if (ensureStt() == null) return@launch
            val vad = runCatching { vadFactory(vadDir) }.getOrNull() ?: return@launch
            val detector = SpeechDetector(vad)
            try {
                micFrames().collect { frame ->
                    if (sessionId != mySession || !inForeground || _phase.value != VoicePhase.Speaking) {
                        throw StopCapture()
                    }
                    val events = detector.feed(frame)
                    if (events.any { it is DetectorEvent.SpeechStart }) {
                        bargeIn()
                        throw StopCapture()
                    }
                }
            } catch (_: StopCapture) {
            } catch (_: MicException) {
            } finally {
                try { (vad as? AutoCloseable)?.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun ensureModelObserver() {
        if (modelObserverJob != null) return
        modelObserverJob = scope.launch {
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
                models.state(VoiceModelId.TTS_KOKORO_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (kokoroDir != null && desired != kokoroDir) {
                        if (_phase.value == VoicePhase.Speaking) stopSpeakingNow()
                        releaseKokoro()
                    }
                }
            }
        }
    }

    private suspend fun ensureStt(): SpeechToText? {
        val dir = models.ready(VoiceModelId.ASR_WHISPER_SMALL)
            ?: models.ready(VoiceModelId.ASR_WHISPER_BASE)
            ?: run {
                releaseStt()
                return null
            }
        val cur = stt
        if (cur != null && sttDir == dir && isSttUsable(cur)) return cur
        releaseStt()
        return sttFactory(dir).also {
            stt = it
            sttDir = dir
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

    private fun ensurePlayer(kokoroReadyDir: File): SpeechPlayer {
        if (kokoroDir != kokoroReadyDir || (kokoro as? SherpaTtsEngine)?.isUsable == false) {
            val old = kokoro
            kokoro = kokoroFactory(kokoroReadyDir)
            kokoroDir = kokoroReadyDir
            if (old is SherpaTtsEngine) scope.launch { old.release() }
        }
        val existing = player
        if (existing != null) return existing
        val audioSink = sink ?: audioSinkFactory().also { sink = it }
        return SpeechPlayer(
            engines = { lang ->
                when (lang) {
                    SpeechLang.EN -> kokoro ?: kokoroFactory(kokoroReadyDir).also {
                        kokoro = it
                        kokoroDir = kokoroReadyDir
                    }
                    SpeechLang.HI -> systemTts ?: systemTtsFactory().also { systemTts = it }
                }
            },
            sink = audioSink,
            synthDispatcher = synthDispatcher,
            customAudioDispatcher = audioDispatcher,
        ).also { player = it }
    }

    private fun releaseKokoro() {
        val old = kokoro
        kokoro = null
        kokoroDir = null
        if (old is SherpaTtsEngine) scope.launch { old.release() }
    }

    private fun stopListeningNow() {
        sessionId++
        activeListenMode = null
        holdEndSignal = null
        listenJob?.cancel()
        listenJob = null
        fallback.stopListening()
        _partial.value = ""
        _level.value = 0f
        if (_phase.value == VoicePhase.Listening) _phase.value = VoicePhase.Idle
    }

    private fun stopSpeakingNow() {
        sessionId++
        bargeInMonitorJob?.cancel()
        bargeInMonitorJob = null
        speakJob?.cancel()
        speakJob = null
        player?.stop()
        fallback.stopSpeaking()
        if (_phase.value == VoicePhase.Speaking) _phase.value = VoicePhase.Idle
    }

    private fun stopAll(clearPendingTurn: Boolean) {
        sessionId++
        if (clearPendingTurn) pendingVoiceTurnId = null
        activeListenMode = null
        holdEndSignal = null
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
        _phase.value = VoicePhase.Idle
    }

    fun shutdown() {
        stopAll(clearPendingTurn = true)
        modelObserverJob?.cancel()
        modelObserverJob = null
        hostTurnsJob?.cancel()
        hostTurnsJob = null
        val oldStt = stt
        val oldKokoro = kokoro
        val oldSys = systemTts
        stt = null
        sttDir = null
        kokoro = null
        kokoroDir = null
        systemTts = null
        player?.release()
        player = null
        sink = null
        fallback.shutdown()
        scope.launch {
            (oldStt as? WhisperStt)?.release()
            (oldKokoro as? SherpaTtsEngine)?.release()
            (oldSys as? SystemTts)?.release()
        }
    }

    companion object {
        const val HANDS_FREE_TIMEOUT_MS = 6_000L
        const val TAP_REQUIRED_SPEECH = "This one needs a tap."
    }
}
