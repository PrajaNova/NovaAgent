package com.prajanova.agent.voice

import com.prajanova.agent.voice.asr.MoonshineStt
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.SpeechPlayer
import com.prajanova.agent.voice.tts.SupertonicTts
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The voice pack's Supertonic voice and speed. */
internal data class PackVoice(val speakerId: Int, val speed: Float)

/**
 * Loads, reuses and releases the voice engines. Silero VAD serves both routes. For each listen and reply the
 * caller names a [VoiceRoute], and one engine is held per direction:
 * - [VoiceRoute.NATIVE]: the phone brain hears and speaks ([nativeStt], [nativeTts]); they hold no model.
 * - [VoiceRoute.PACK]: Moonshine and Supertonic, loaded on first use from their downloaded folders.
 * Going back to native releases the pack engines, so only one engine's models stay in memory.
 */
internal class VoiceEngines(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val vadFactory: (File) -> VadEngine,
    private val nativeStt: () -> SpeechToText,
    private val nativeTts: () -> TtsEngine,
    private val packStt: (File) -> SpeechToText,
    private val packTts: (File, PackVoice) -> TtsEngine,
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
    private var sttRoute: VoiceRoute? = null
    private var sttDir: File? = null
    private var tts: TtsEngine? = null
    private var ttsRoute: VoiceRoute? = null
    private var ttsDir: File? = null
    private var ttsVoice: PackVoice? = null
    private var playerGapMs: Int = -1
    private var sink: AudioSink? = null
    var player: SpeechPlayer? = null
        private set
    private var modelObserverJob: Job? = null

    fun ensureModelObserver() {
        if (modelObserverJob != null) return
        modelObserverJob = scope.launch {
            launch {
                models.state(VoiceModelId.VAD).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (cachedVadDir != null && desired != cachedVadDir) releaseVad()
                }
            }
            launch {
                models.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (sttDir != null && desired != sttDir) releaseStt()
                }
            }
            launch {
                models.state(VoiceModelId.TTS_SUPERTONIC_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (ttsDir != null && desired != ttsDir) releaseTts()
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

    /** The speech-to-text for [route], or null when the voice pack's Moonshine isn't downloaded. */
    suspend fun ensureStt(route: VoiceRoute): SpeechToText? {
        if (route == VoiceRoute.NATIVE) {
            if (sttRoute != VoiceRoute.NATIVE) {
                releaseStt()
                stt = nativeStt()
                sttRoute = VoiceRoute.NATIVE
            }
            return stt
        }
        val dir = models.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN) ?: run {
            releaseStt()
            return null
        }
        val cur = stt
        if (cur != null && sttRoute == VoiceRoute.PACK && sttDir == dir && isSttUsable(cur)) return cur
        releaseStt()
        return packStt(dir).also {
            stt = it
            sttRoute = VoiceRoute.PACK
            sttDir = dir
        }
    }

    private fun isSttUsable(engine: SpeechToText): Boolean = (engine as? MoonshineStt)?.isUsable ?: true

    fun releaseStt() {
        val old = stt
        stt = null
        sttRoute = null
        sttDir = null
        when (old) {
            is MoonshineStt -> scope.launch { old.release() }
            is AutoCloseable -> try { old.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Makes [route]'s text-to-speech current, or returns false when the voice pack's Supertonic isn't
     * downloaded. Same model, new voice or speed: Supertonic switches in place without reloading.
     */
    private suspend fun ensureTts(route: VoiceRoute, voice: PackVoice): Boolean {
        if (route == VoiceRoute.NATIVE) {
            if (ttsRoute != VoiceRoute.NATIVE) {
                releaseTts()
                tts = nativeTts()
                ttsRoute = VoiceRoute.NATIVE
            }
            return true
        }
        val dir = models.ready(VoiceModelId.TTS_SUPERTONIC_EN) ?: run {
            releaseTts()
            return false
        }
        val engine = tts
        val reuse = engine is SupertonicTts && ttsRoute == VoiceRoute.PACK && ttsDir == dir && engine.isUsable
        if (reuse) {
            if (ttsVoice != voice) {
                (engine as SupertonicTts).configure(voice.speakerId, voice.speed)
                ttsVoice = voice
            }
            return true
        }
        releaseTts()
        tts = packTts(dir, voice)
        ttsRoute = VoiceRoute.PACK
        ttsDir = dir
        ttsVoice = voice
        return true
    }

    fun releaseTts() {
        val old = tts
        tts = null
        ttsRoute = null
        ttsDir = null
        ttsVoice = null
        when (old) {
            is SupertonicTts -> scope.launch { old.release() }
            is AutoCloseable -> try { old.close() } catch (_: Throwable) {}
        }
    }

    /**
     * Loads Supertonic in the background while the user is still talking, so the first reply is not delayed
     * by a model load. Only on the voice pack route: the native route has nothing to warm. Best effort.
     */
    fun prewarmSpeech(route: VoiceRoute, voice: PackVoice) {
        if (route != VoiceRoute.PACK) return
        scope.launch {
            try {
                if (ensureTts(route, voice)) (tts as? SupertonicTts)?.warmUp()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    /** The speech player speaking with [route]'s engine, or null when the voice pack isn't downloaded. */
    suspend fun ensurePlayer(route: VoiceRoute, voice: PackVoice, gapMs: Int): SpeechPlayer? {
        if (!ensureTts(route, voice)) return null
        val existing = player
        // The gap is a SpeechPlayer construction param, so a pacing change rebuilds the player (the shared
        // sink and the injected audio dispatcher are kept, so nothing native leaks).
        if (existing != null && playerGapMs == gapMs) return existing
        val audioSink = sink ?: audioSinkFactory().also { sink = it }
        playerGapMs = gapMs
        return SpeechPlayer(
            engine = { checkNotNull(tts) { "no voice engine" } },
            sink = audioSink,
            gapMs = gapMs,
            synthDispatcher = synthDispatcher,
            customAudioDispatcher = audioDispatcher,
        ).also { player = it }
    }

    /** Releases the speech engines and the player while keeping the cached VAD. */
    fun releaseIdleSpeech() {
        player?.release()
        player = null
        sink = null
        releaseStt()
        releaseTts()
    }

    fun shutdown() {
        modelObserverJob?.cancel()
        modelObserverJob = null
        player?.release()
        player = null
        sink = null
        releaseStt()
        releaseTts()
        scope.launch { releaseVad() }
    }
}
