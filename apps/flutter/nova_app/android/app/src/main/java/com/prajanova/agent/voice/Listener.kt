package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.asr.LiveTranscriber
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.vad.DetectorEvent
import com.prajanova.agent.voice.vad.SpeechDetector
import com.prajanova.agent.voice.vad.VadEngine
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ListenMode { TAP, HOLD, TALK, BUBBLE }

internal class StopCapture : CancellationException("stop capture")

/**
 * Listens for one utterance for [VoiceController]: the mic through Silero VAD and live Whisper partials, or the
 * system recognizer when the models are missing, then hands the final text to [VoiceController.handleTranscript].
 */
internal class Listener(
    private val c: VoiceController,
    private val engines: VoiceEngines,
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val fallback: VoiceFallback,
    private val micFactory: (echoCancel: Boolean, noiseReduction: Boolean) -> MicStream,
    private val uptimeMs: () -> Long,
    private val vadDispatcher: CoroutineDispatcher,
    private val clockMs: () -> Long,
    private val timingLog: ((String) -> Unit)?,
    private val trace: ((String) -> Unit)? = null,
    private val onListeningStarted: () -> Unit,
    private val micOwner: MicOwner = MicOwner.shared,
) {
    private class VadFrame(
        val events: List<DetectorEvent>,
        val speechSamples: Int,
        val audioSnapshot: FloatArray?,
        val speechStartLeadMs: Long,
        val eventTimeMs: Long,
        val aecActive: Boolean,
    )

    var activeListenMode: ListenMode? = null
    var holdEndSignal: CompletableDeferred<Unit>? = null
    var usingFallback = false
    var listenJob: Job? = null
    var fallbackTimeoutJob: Job? = null
    private var downloadHintShown = false

    fun launchListen(mode: ListenMode, timeoutMs: Long?, clearMessage: Boolean = true) {
        // A muted Talk / bubble loop waits idle; VoiceController.setMuted(false) starts listening again.
        if (c.muted.value && (mode == ListenMode.TALK || mode == ListenMode.BUBBLE)) {
            c.speaker.stopSpeakingNow()
            c._partial.value = ""
            c._level.value = 0f
            c._phase.value = VoicePhase.Idle
            return
        }
        c.thinkingTimeoutJob?.cancel()
        c.thinkingTimeoutJob = null
        c.speaker.stopSpeakingNow()
        val prevListen = listenJob
        val prevBarge = c.speaker.bargeInMonitorJob
        val mySession = ++c.sessionId
        activeListenMode = mode
        usingFallback = false
        val holdSignal = if (mode == ListenMode.HOLD) CompletableDeferred<Unit>() else null
        holdEndSignal = holdSignal
        c._partial.value = ""
        c._level.value = 0f
        if (clearMessage) c._message.value = null
        c._phase.value = VoicePhase.Listening
        engines.prewarmSpeech()
        onListeningStarted()

        listenJob = scope.launch {
            try {
                prevBarge?.cancelAndJoin()
                prevListen?.cancelAndJoin()
                engines.ensureModelObserver()
                val vadDir = models.ready(VoiceModelId.VAD)
                val currentStt = engines.ensureStt()
                if (vadDir == null || currentStt == null) {
                    runFallbackListen(mySession, holdSignal, timeoutMs)
                    return@launch
                }
                val vad = try {
                    engines.ensureVad(vadDir)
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
                if (c.sessionId == mySession) {
                    c.clearLoopModes()
                    c._partial.value = ""
                    c._level.value = 0f
                    c._phase.value = VoicePhase.Idle
                    c._message.value = t.message?.takeIf { it.isNotBlank() } ?: "Voice input failed"
                }
            }
        }
    }

    private fun runFallbackListen(
        mySession: Long,
        holdSignal: CompletableDeferred<Unit>?,
        timeoutMs: Long?,
    ) {
        if (c.sessionId != mySession || !c.canRunVoice()) return
        if (holdSignal?.isCompleted == true) {
            c._partial.value = ""
            c._phase.value = VoicePhase.Idle
            return
        }
        usingFallback = true
        val micTapMs = uptimeMs()
        if (!downloadHintShown) {
            downloadHintShown = true
            c._message.value = "Download better voice in Settings"
        }
        val startCard = c.host?.visibleVoiceCard()
        if (timeoutMs != null) {
            fallbackTimeoutJob?.cancel()
            fallbackTimeoutJob = scope.launch {
                delay(timeoutMs)
                if (c.sessionId == mySession && c._phase.value == VoicePhase.Listening && usingFallback) {
                    c.sessionId++
                    usingFallback = false
                    fallback.stopListening()
                    c.clearLoopMode(activeListenMode)
                    c._partial.value = ""
                    c._level.value = 0f
                    c._phase.value = VoicePhase.Idle
                }
            }
        }
        fallback.startListening(
            onPartial = { text ->
                if (c.sessionId == mySession) {
                    if (text.isNotEmpty()) c.speaker.clearPendingVoiceTurn()
                    fallbackTimeoutJob?.cancel()
                    c._partial.value = text
                }
            },
            onResult = { text ->
                fallbackTimeoutJob?.cancel()
                scope.launch {
                    if (c.sessionId != mySession) return@launch
                    usingFallback = false
                    c._partial.value = ""
                    c.handleTranscript(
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
                if (c.sessionId == mySession) {
                    usingFallback = false
                    c.clearLoopModes()
                    c._partial.value = ""
                    c._level.value = 0f
                    c._phase.value = VoicePhase.Idle
                    if (err.isNotBlank()) c._message.value = err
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
        val echoCancel = c.speaker.shouldUseEchoCancel()
        val captureSettings = c.host?.currentSettings() ?: LauncherSettings()
        val endSilenceMs = ListenSensitivity.fromName(captureSettings.voiceListenSensitivity).endSilenceMs
        val transcriber = LiveTranscriber(currentStt, scope, clockMs = clockMs)
        val captureStartMs = clockMs()
        var mic: MicStream? = null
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
        val everAecRef = AtomicBoolean(false)
        val timedOut = AtomicBoolean(false)
        val fallbackStartCard = c.host?.visibleVoiceCard()
        var loggedEnd = false
        fun logEnd(reason: String) {
            if (loggedEnd) return
            loggedEnd = true
            val aec = sessionAecActive || sessionAecRef.get() || everAecRef.get() || (mic?.aecActive == true)
            trace?.invoke("listen end mode=$mode reason=$reason ms=${clockMs() - captureStartMs} aec=$aec")
        }

        micOwner.claimVoice()
        try {
            if (c.sessionId != mySession || !c.canRunVoice()) {
                logEnd("cancelled")
                return
            }
            val openedMic = micFactory(echoCancel, captureSettings.voiceNoiseReduction)
            mic = openedMic

            val detectorFlow = flow {
                engines.vadMutex.withLock {
                    val detector = SpeechDetector(vad, endSilenceMs = endSilenceMs, maxUtteranceMs = VoiceTuning.MAX_UTTERANCE_MS)
                    detector.reset()
                    var localSpeechStarted = false
                    var localInHangover = false
                    try {
                        openedMic.frames().collect { frame ->
                            if (openedMic.aecActive) everAecRef.set(true)
                            if (c.sessionId != mySession || !c.canRunVoice()) throw StopCapture()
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
                                        sessionAecRef.set(openedMic.aecActive)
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
                                    aecActive = openedMic.aecActive,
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

            coroutineScope {
                val captureJob = launch {
                    detectorFlow.collect { frame ->
                        if (c.sessionId != mySession || !c.canRunVoice()) throw StopCapture()
                        val events = frame.events
                        val endsOrEntersHangover = events.any {
                            it is DetectorEvent.SpeechEnd || it is DetectorEvent.SpeechEnding
                        }
                        for (ev in events) {
                            when (ev) {
                                is DetectorEvent.Level -> {
                                    c._level.value = ev.rms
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
                                    c.speaker.clearPendingVoiceTurn()
                                    timeoutJob?.cancel()
                                    speechStarted = true
                                    inHangover = false
                                    audioStartMs = frame.eventTimeMs - frame.speechStartLeadMs
                                    sessionAecActive = frame.aecActive
                                    startCard = c.host?.visibleVoiceCard()
                                    lastSpeechSamples = frame.speechSamples
                                    if (partialJob == null) {
                                        partialJob = launch {
                                            transcriber.partial.collect { c._partial.value = it }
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
                            if (!speechStartedFlag.get() && c.sessionId == mySession) {
                                timedOut.set(true)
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
                        if (c.sessionId == mySession) captureJob.cancel(StopCapture())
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
            logEnd(
                when (e) {
                    is MicException.PermissionDenied -> "mic_permission_denied"
                    is MicException.MicBusy -> "mic_busy"
                    is MicException.Silenced -> "mic_silenced"
                    is MicException.Unavailable -> "mic_unavailable"
                },
            )
            if (c.sessionId == mySession) {
                c.clearLoopModes()
                c._partial.value = ""
                c._level.value = 0f
                c._phase.value = VoicePhase.Idle
                c._message.value = e.message ?: "Microphone unavailable"
            }
            return
        } catch (e: CancellationException) {
            if (e !is StopCapture) {
                logEnd("cancelled")
                throw e
            }
        } finally {
            micOwner.releaseVoice()
            partialJob?.cancel()
            c._level.value = 0f
        }

        if (c.sessionId != mySession || !c.canRunVoice()) {
            logEnd("cancelled")
            return
        }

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
            logEnd(
                when {
                    timedOut.get() -> "no_speech_timeout"
                    holdEnded -> "hold_end"
                    else -> "empty_audio"
                },
            )
            c.clearLoopMode(mode)
            c._partial.value = ""
            c._phase.value = VoicePhase.Idle
            return
        }

        val finishStartMs = clockMs()
        val transcript = try {
            transcriber.finish(finishAudio).also {
                // 16 kHz mono: samples / 16 = ms. Excludes the VAD hangover before capture ends.
                timingLog?.invoke("stt audio=${finishAudio.size / 16}ms captureEnd→text=${clockMs() - finishStartMs}ms")
            }
        } catch (e: CancellationException) {
            logEnd("cancelled")
            throw e
        } catch (e: Exception) {
            logEnd("stt_error")
            if (!engines.isSttUsable(currentStt)) engines.releaseStt()
            if (c.sessionId == mySession) {
                c.clearLoopModes()
                c._partial.value = ""
                c._phase.value = VoicePhase.Idle
                c._message.value = e.message ?: "Speech recognition failed"
            }
            return
        }

        if (c.sessionId != mySession || !c.canRunVoice()) {
            logEnd("cancelled")
            return
        }
        logEnd(if (endedByVad) "vad_end" else if (holdEnded) "hold_end" else "empty_audio")
        c._partial.value = ""
        c.handleTranscript(
            mySession = mySession,
            rawText = transcript.text,
            startCard = if (speechStarted) startCard else fallbackStartCard,
            audioStartMs = if (speechStarted) audioStartMs else audioStartMsRef.get(),
            aecActive = if (speechStarted) sessionAecActive else sessionAecRef.get(),
            usedFallback = false,
        )
    }

    fun stopListeningNow() {
        c.sessionId++
        activeListenMode = null
        holdEndSignal = null
        usingFallback = false
        fallbackTimeoutJob?.cancel()
        fallbackTimeoutJob = null
        listenJob?.cancel()
        listenJob = null
        fallback.stopListening()
        c._partial.value = ""
        c._level.value = 0f
        if (c._phase.value == VoicePhase.Listening) c._phase.value = VoicePhase.Idle
    }
}
