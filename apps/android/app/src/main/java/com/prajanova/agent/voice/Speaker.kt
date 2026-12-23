package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicOwner
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.SpeechText
import com.prajanova.agent.voice.tts.TtsModelException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

/**
 * Speaks replies for [VoiceController]: bridges a reply stream into Supertonic TTS or the system fallback, one
 * speak turn at a time, and watches the mic while speaking so the user can talk over it (barge-in).
 */
internal class Speaker(
    private val c: VoiceController,
    private val engines: VoiceEngines,
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val fallback: VoiceFallback,
    private val micFactory: (echoCancel: Boolean, noiseReduction: Boolean) -> MicStream,
    private val hasMicPermission: () -> Boolean,
    private val uptimeMs: () -> Long,
    private val vadDispatcher: CoroutineDispatcher,
    private val clockMs: () -> Long,
    private val timingLog: ((String) -> Unit)?,
    private val micOwner: MicOwner = MicOwner.shared,
) {
    val outputLevel = MutableStateFlow(0f)
    val readingAloud = MutableStateFlow(false)

    var speakJob: Job? = null
    var bargeInMonitorJob: Job? = null
    var pendingVoiceTurnId: Long? = null
    var pendingReplyTurnId: Long? = null
    var pendingReplyJob: Job? = null

    @Volatile var ttsPlaying = false
    @Volatile var lastTtsStoppedAtMs = Long.MIN_VALUE
    @Volatile var readingAloudSession = -1L

    fun clearPendingVoiceTurn() {
        pendingVoiceTurnId = null
        pendingReplyTurnId = null
        pendingReplyJob?.cancel()
        pendingReplyJob = null
    }

    /**
     * Waits for the first non-empty delta on [textFlow] before starting TTS playback, so a Thinking
     * timeout can return the UI to Idle or Listening without severing the reply stream.
     */
    fun awaitAndSpeakReply(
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
                        val settings = c.host?.currentSettings()
                        if (!c.canRunVoice() || (!c.isLooping() && settings?.voiceReply != true)) {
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
                        if (c._phase.value == VoicePhase.Thinking) {
                            c.finishNonSpeakingTurn(c.isLooping())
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

    fun speakNotice(mySession: Long, text: String, preferFallback: Boolean) {
        if (c.sessionId != mySession || !c.canRunVoice()) return
        startSpeakTurn(
            turnId = -1L,
            textFlow = flowOf(text),
            allowHandsFree = false,
            preferFallback = preferFallback,
            openingOnly = false,
        )
    }

    fun startSpeakTurn(
        turnId: Long,
        textFlow: Flow<String>,
        allowHandsFree: Boolean,
        preferFallback: Boolean = false,
        maxSentences: Int = VoiceController.VOICE_MAX_SENTENCES,
        maxSeconds: Float = if (c.isLooping()) VoiceController.TALK_MAX_SECONDS else VoiceController.SINGLE_MAX_SECONDS,
        allowBargeIn: Boolean = true,
        openingOnly: Boolean = true,
        allowBackground: Boolean = false,
    ): Job {
        c.listener.stopListeningNow()
        val prevSpeak = speakJob
        val prevBarge = bargeInMonitorJob
        val mySession = ++c.sessionId
        val isReadAloud = !allowBargeIn
        readingAloudSession = if (isReadAloud) mySession else -1L
        readingAloud.value = isReadAloud
        val job = scope.launch {
            var playWatcherJob: Job? = null
            var levelWatcherJob: Job? = null
            try {
                prevBarge?.cancel()
                prevSpeak?.cancelAndJoin()
                engines.ensureModelObserver()
                if (c.sessionId != mySession || (!c.canRunVoice() && !allowBackground)) return@launch

                var gotText = false
                var firstTextMs = -1L
                var firstAudioLogged = false
                fun logFirstAudio() {
                    if (firstAudioLogged || firstTextMs < 0) return
                    firstAudioLogged = true
                    timingLog?.invoke("tts firstText→firstAudio=${clockMs() - firstTextMs}ms")
                }
                val trackedFlow = textFlow.onEach { delta ->
                    if (!gotText && delta.isNotEmpty() && c.sessionId == mySession) {
                        gotText = true
                        firstTextMs = clockMs()
                        c.thinkingTimeoutJob?.cancel()
                        c.thinkingTimeoutJob = null
                        c._phase.value = VoicePhase.Speaking
                    }
                }

                val settings = c.host?.currentSettings() ?: LauncherSettings()

                val ttsReadyDir = if (preferFallback) null else models.ready(VoiceModelId.TTS_SUPERTONIC_EN)
                if (ttsReadyDir != null) {
                    val speechPlayer = engines.ensurePlayer(
                        ttsReadyDir,
                        settings.voiceSpeakerId,
                        settings.voiceSpeed,
                        VoicePacing.fromName(settings.voicePacing).gapMs,
                    )
                    levelWatcherJob = launch {
                        speechPlayer.level.collect { outputLevel.value = it }
                    }
                    playWatcherJob = launch {
                        speechPlayer.playing.collect { playing ->
                            if (playing && c.sessionId == mySession && c.canRunVoice()) {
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
                        openingOnly = openingOnly,
                        moreLine = VoiceController.MORE_ON_SCREEN,
                        allLine = VoiceController.ALL_ON_SCREEN,
                    )
                    playWatcherJob.cancel()
                    levelWatcherJob.cancel()
                    outputLevel.value = 0f
                    if (ttsPlaying || result.spoke) {
                        ttsPlaying = false
                        lastTtsStoppedAtMs = uptimeMs()
                    }
                    bargeInMonitorJob?.cancel()
                    bargeInMonitorJob = null
                    if (c.sessionId != mySession) return@launch
                    if (result.moreOnScreen && turnId > 0L) c.host?.markMoreOnScreen(turnId)
                    if (result.error != null) {
                        if (result.error is TtsModelException) engines.releaseTts()
                        c._message.value = result.error.message
                    }
                    c.finishSpeaking(mySession, gotText, allowHandsFree)
                } else {
                    val sb = StringBuilder()
                    trackedFlow.collect { sb.append(it) }
                    if (c.sessionId != mySession) return@launch
                    val full = sb.toString().trim()
                    if (full.isEmpty()) {
                        c.finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                        return@launch
                    }
                    val toSpeak: String
                    val moreOnScreen: Boolean
                    if (openingOnly) {
                        val opening = SpeechText.opening(full, final = true, maxSentences = maxSentences)
                        if (opening.sentences.isEmpty() && !opening.cut) {
                            c.finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                            return@launch
                        }
                        toSpeak = when {
                            opening.sentences.isEmpty() -> VoiceController.ALL_ON_SCREEN
                            opening.cut -> (opening.sentences + VoiceController.MORE_ON_SCREEN).joinToString(" ")
                            else -> opening.sentences.joinToString(" ")
                        }
                        moreOnScreen = opening.cut
                    } else {
                        val sentences = SpeechText.sentences(full)
                        if (sentences.isEmpty()) {
                            c.finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                            return@launch
                        }
                        toSpeak = sentences.take(maxSentences).joinToString(" ")
                        moreOnScreen = sentences.size > maxSentences
                    }
                    playWatcherJob = launch {
                        fallback.state.map { it.speaking }.distinctUntilChanged().collect { playing ->
                            if (playing && c.sessionId == mySession && c.canRunVoice()) {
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
                    if (c.sessionId != mySession) return@launch
                    if (moreOnScreen && turnId > 0L) c.host?.markMoreOnScreen(turnId)
                    if (err != null) {
                        c._message.value = err
                        c.finishSpeaking(mySession, gotText = false, allowHandsFree = false)
                        return@launch
                    }
                    c.finishSpeaking(mySession, gotText = true, allowHandsFree = allowHandsFree)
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
                if (c.sessionId == mySession) {
                    c.clearLoopModes()
                    c._phase.value = VoicePhase.Idle
                    c._message.value = t.message?.takeIf { it.isNotBlank() } ?: "Speech playback failed"
                }
            } finally {
                playWatcherJob?.cancel()
                levelWatcherJob?.cancel()
                outputLevel.value = 0f
                if (ttsPlaying) {
                    ttsPlaying = false
                    lastTtsStoppedAtMs = uptimeMs()
                }
                if (readingAloudSession == mySession) {
                    readingAloudSession = -1L
                    readingAloud.value = false
                }
            }
        }
        speakJob = job
        return job
    }

    private fun frameRms(frame: FloatArray): Float {
        if (frame.isEmpty()) return 0f
        var sum = 0.0
        for (x in frame) sum += x * x
        return kotlin.math.sqrt(sum / frame.size).toFloat()
    }

    private fun startBargeInMonitor(mySession: Long) {
        if (!c.canRunVoice() || !hasMicPermission()) return
        val prevBarge = bargeInMonitorJob
        bargeInMonitorJob = scope.launch {
            prevBarge?.cancelAndJoin()
            val vadDir = models.ready(VoiceModelId.VAD) ?: return@launch
            val vad = try {
                engines.ensureVad(vadDir)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                return@launch
            }
            micOwner.claimVoice()
            try {
                if (c.sessionId != mySession || !c.canRunVoice() || c._phase.value != VoicePhase.Speaking) {
                    return@launch
                }
                // No volume boost or noise suppression here: the gate compares the mic level with the assistant's own
                // output level, and automatic gain would change it underneath the comparison.
                val mic = micFactory(true, false)
                val monitorStartedMs = clockMs()
                val gate = BargeInGate()
                val monitorFlow = flow {
                    engines.vadMutex.withLock {
                        mic.frames().collect { frame ->
                            if (c.sessionId != mySession || !c.canRunVoice() || c._phase.value != VoicePhase.Speaking) {
                                throw StopCapture()
                            }
                            val elapsed = clockMs() - monitorStartedMs
                            val micRms = frameRms(frame)
                            val outLevel = engines.player?.outputPeak ?: 0f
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
                monitorFlow.collect {
                    if (c.sessionId == mySession && c.canRunVoice() && c._phase.value == VoicePhase.Speaking) {
                        c.bargeIn()
                    }
                }
            } catch (_: StopCapture) {
            } catch (_: MicException) {
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            } finally {
                micOwner.releaseVoice()
            }
        }
    }

    fun stopSpeakingNow(clearReadingAloud: Boolean = true) {
        c.sessionId++
        if (clearReadingAloud) {
            readingAloudSession = -1L
            readingAloud.value = false
        }
        if (ttsPlaying) {
            ttsPlaying = false
            lastTtsStoppedAtMs = uptimeMs()
        }
        bargeInMonitorJob?.cancel()
        bargeInMonitorJob = null
        speakJob?.cancel()
        speakJob = null
        engines.player?.stop()
        fallback.stopSpeaking()
        outputLevel.value = 0f
        if (c._phase.value == VoicePhase.Speaking) c._phase.value = VoicePhase.Idle
    }

    fun shouldUseEchoCancel(): Boolean =
        ttsPlaying || (lastTtsStoppedAtMs != Long.MIN_VALUE && (uptimeMs() - lastTtsStoppedAtMs) < VoiceController.TTS_CONFIRM_COOLDOWN_MS)
}
