package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.asr.MoonshineStt
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.SpeechLang
import com.prajanova.agent.voice.tts.SpeechPlayer
import com.prajanova.agent.voice.tts.SupertonicTts
import com.prajanova.agent.voice.tts.SystemTts
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Loads, reuses and releases the voice engines (Silero VAD, Moonshine, Supertonic and system TTS, the speech player),
 * lazily on first voice use, and drops a cached engine when its model is replaced or deleted.
 */
internal class VoiceEngines(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val vadFactory: (File) -> VadEngine,
    private val sttFactory: (File) -> SpeechToText,
    private val ttsFactory: (File, Int, Float) -> TtsEngine,
    private val systemTtsFactory: (Float) -> TtsEngine,
    private val audioSinkFactory: () -> AudioSink,
    private val synthDispatcher: CoroutineDispatcher,
    private val audioDispatcher: CoroutineDispatcher?,
    private val vadDispatcher: CoroutineDispatcher,
    /** The attached chat host's settings, or null when none is attached. */
    private val settings: () -> LauncherSettings?,
    /** Called before the TTS engine is dropped because its model changed. */
    private val onTtsChanging: () -> Unit,
) {
    private var cachedVad: VadEngine? = null
    private var cachedVadDir: File? = null
    /** Held while a mic loop feeds the VAD, so the engine is never swapped under it. */
    val vadMutex = Mutex()

    private var stt: SpeechToText? = null
    private var sttDir: File? = null
    private var tts: TtsEngine? = null
    private var ttsDir: File? = null
    private var ttsSpeakerId: Int = 0
    private var ttsSpeed: Float = 1.0f
    private var playerGapMs: Int = -1
    private var systemTts: TtsEngine? = null
    private var systemTtsSpeed: Float = 1.0f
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
                    if (cachedVadDir != null && desired != cachedVadDir) {
                        releaseVad()
                    }
                }
            }
            launch {
                models.state(VoiceModelId.ASR_MOONSHINE_BASE_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (sttDir != null && desired != sttDir) {
                        releaseStt()
                    }
                }
            }
            launch {
                models.state(VoiceModelId.TTS_SUPERTONIC_EN).drop(1).collect { st ->
                    val desired = (st as? ModelState.Ready)?.dir
                    if (ttsDir != null && desired != ttsDir) {
                        onTtsChanging()
                        releaseTts()
                    }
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

    suspend fun ensureStt(): SpeechToText? {
        val dir = models.ready(VoiceModelId.ASR_MOONSHINE_BASE_EN) ?: run {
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

    fun isSttUsable(engine: SpeechToText): Boolean =
        (engine as? MoonshineStt)?.isUsable ?: true

    suspend fun releaseStt() {
        val old = stt
        stt = null
        sttDir = null
        (old as? MoonshineStt)?.release()
    }

    /**
     * The English voice engine for [ttsReadyDir]: reuses the loaded one and only switches voice or speed in
     * place; builds a new engine when the model directory changes or the old one failed for good.
     */
    private fun ensureTts(ttsReadyDir: File, speakerId: Int, speed: Float): TtsEngine {
        val engine = tts
        val modelChanged = ttsDir != ttsReadyDir || (engine as? SupertonicTts)?.isUsable == false
        val voiceChanged = ttsSpeakerId != speakerId || ttsSpeed != speed
        if (modelChanged || (voiceChanged && engine !is SupertonicTts)) {
            val old = tts
            tts = ttsFactory(ttsReadyDir, speakerId, speed)
            ttsDir = ttsReadyDir
            ttsSpeakerId = speakerId
            ttsSpeed = speed
            if (old is SupertonicTts) scope.launch { old.release() }
        } else if (voiceChanged && engine is SupertonicTts) {
            // Same model, different voice or speed: reuse the loaded model. Rebuilding the engine would reload
            // the model and delay the next reply.
            engine.configure(speakerId, speed)
            ttsSpeakerId = speakerId
            ttsSpeed = speed
        }
        return checkNotNull(tts)
    }

    /**
     * Loads the voice model in the background while the user is still talking, so the first reply is not
     * delayed by a model load. Best effort and idempotent.
     */
    fun prewarmSpeech() {
        scope.launch {
            val dir = models.ready(VoiceModelId.TTS_SUPERTONIC_EN) ?: return@launch
            val s = settings() ?: LauncherSettings()
            // Best effort: a load failure surfaces on the next real synth, not here.
            try {
                (ensureTts(dir, s.voiceSpeakerId, s.voiceSpeed) as? SupertonicTts)?.warmUp()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
            }
        }
    }

    fun ensurePlayer(ttsReadyDir: File, speakerId: Int, speed: Float, gapMs: Int): SpeechPlayer {
        ensureTts(ttsReadyDir, speakerId, speed)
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
                    SpeechLang.EN -> tts ?: ttsFactory(ttsReadyDir, ttsSpeakerId, ttsSpeed).also {
                        tts = it
                        ttsDir = ttsReadyDir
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

    fun releaseTts() {
        val old = tts
        tts = null
        ttsDir = null
        if (old is SupertonicTts) scope.launch { old.release() }
    }

    fun shutdown() {
        modelObserverJob?.cancel()
        modelObserverJob = null
        val oldStt = stt
        val oldTts = tts
        val oldSys = systemTts
        stt = null
        sttDir = null
        tts = null
        ttsDir = null
        systemTts = null
        player?.release()
        player = null
        sink = null
        scope.launch {
            releaseVad()
            (oldStt as? MoonshineStt)?.release()
            (oldTts as? SupertonicTts)?.release()
            (oldSys as? SystemTts)?.release()
        }
    }
}
