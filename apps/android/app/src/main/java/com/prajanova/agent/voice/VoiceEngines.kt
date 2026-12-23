package com.prajanova.agent.voice

import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.SpeechPlayer
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Loads, reuses and releases the voice engines: Silero VAD (a downloaded model, dropped when it is replaced
 * or deleted), and the speech-to-text, text-to-speech and speech player, which run through the phone brain
 * (LFM3-Omni) and so hold no model of their own.
 */
internal class VoiceEngines(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val vadFactory: (File) -> VadEngine,
    private val sttFactory: () -> SpeechToText,
    private val ttsFactory: () -> TtsEngine,
    private val audioSinkFactory: () -> AudioSink,
    private val synthDispatcher: CoroutineDispatcher,
    private val audioDispatcher: CoroutineDispatcher?,
    private val vadDispatcher: CoroutineDispatcher,
) {
    private var cachedVad: VadEngine? = null
    private var cachedVadDir: File? = null
    /** Held while a mic loop feeds the VAD, so the engine is never swapped under it. */
    val vadMutex = Mutex()

    private var stt: SpeechToText? = null
    private var tts: TtsEngine? = null
    private var playerGapMs: Int = -1
    private var sink: AudioSink? = null
    var player: SpeechPlayer? = null
        private set
    private var modelObserverJob: Job? = null

    fun ensureModelObserver() {
        if (modelObserverJob != null) return
        modelObserverJob = scope.launch {
            models.state(VoiceModelId.VAD).drop(1).collect { st ->
                val desired = (st as? ModelState.Ready)?.dir
                if (cachedVadDir != null && desired != cachedVadDir) {
                    releaseVad()
                }
            }
        }
    }

    suspend fun ensureVad(dir: File): VadEngine = withContext(vadDispatcher) {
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

    fun ensureStt(): SpeechToText = stt ?: sttFactory().also { stt = it }

    fun ensurePlayer(gapMs: Int): SpeechPlayer {
        val existing = player
        // The gap is a SpeechPlayer construction param, so a pacing change rebuilds the player (the shared
        // sink and the injected audio dispatcher are kept, so nothing native leaks).
        if (existing != null && playerGapMs == gapMs) return existing
        val audioSink = sink ?: audioSinkFactory().also { sink = it }
        playerGapMs = gapMs
        return SpeechPlayer(
            engine = { tts ?: ttsFactory().also { tts = it } },
            sink = audioSink,
            gapMs = gapMs,
            synthDispatcher = synthDispatcher,
            customAudioDispatcher = audioDispatcher,
        ).also { player = it }
    }

    /** Releases the speech player while keeping the cached VAD. */
    fun releaseIdleSpeech() {
        player?.release()
        player = null
        sink = null
    }

    fun shutdown() {
        modelObserverJob?.cancel()
        modelObserverJob = null
        stt = null
        tts = null
        player?.release()
        player = null
        sink = null
        scope.launch { releaseVad() }
    }
}
