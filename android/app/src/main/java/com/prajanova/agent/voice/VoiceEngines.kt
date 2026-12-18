package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.asr.WhisperStt
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.PocketTts
import com.prajanova.agent.voice.tts.SpeechLang
import com.prajanova.agent.voice.tts.SpeechPlayer
import com.prajanova.agent.voice.tts.SystemTts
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
 * Loads, reuses and releases the voice engines (Silero VAD, Whisper, Pocket and system TTS, the speech player),
 * lazily on first voice use, and drops a cached engine when its model is replaced or deleted.
 */
internal class VoiceEngines(
    private val models: VoiceModelStore,
    private val scope: CoroutineScope,
    private val vadFactory: (File) -> VadEngine,
    private val sttFactory: (File, englishOnly: Boolean) -> SpeechToText,
    private val pocketFactory: (File, Int, Float) -> TtsEngine,
    private val systemTtsFactory: (Float) -> TtsEngine,
    private val audioSinkFactory: () -> AudioSink,
    private val synthDispatcher: CoroutineDispatcher,
    private val audioDispatcher: CoroutineDispatcher?,
    private val vadDispatcher: CoroutineDispatcher,
    /** The attached chat host's settings, or null when none is attached. */
    private val settings: () -> LauncherSettings?,
    /** Called before the Pocket engine is dropped because its model changed. */
    private val onPocketChanging: () -> Unit,
) {
    private var cachedVad: VadEngine? = null
    private var cachedVadDir: File? = null
    /** Held while a mic loop feeds the VAD, so the engine is never swapped under it. */
    val vadMutex = Mutex()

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
                        onPocketChanging()
                        releasePocket()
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
        val hindi = settings()?.voiceHindi ?: false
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

    fun isSttUsable(engine: SpeechToText): Boolean =
        (engine as? WhisperStt)?.isUsable ?: true

    suspend fun releaseStt() {
        val old = stt
        stt = null
        sttDir = null
        (old as? WhisperStt)?.release()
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
    fun prewarmSpeech() {
        scope.launch {
            val dir = models.ready(VoiceModelId.TTS_POCKET_EN) ?: return@launch
            val s = settings() ?: LauncherSettings()
            (ensurePocket(dir, s.voiceSpeakerId, s.voiceSpeed) as? PocketTts)?.warmUp()
        }
    }

    fun ensurePlayer(pocketReadyDir: File, speakerId: Int, speed: Float, gapMs: Int): SpeechPlayer {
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

    fun releasePocket() {
        val old = pocket
        pocket = null
        pocketDir = null
        if (old is PocketTts) scope.launch { old.release() }
    }

    fun shutdown() {
        modelObserverJob?.cancel()
        modelObserverJob = null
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
        scope.launch {
            releaseVad()
            (oldStt as? WhisperStt)?.release()
            (oldPocket as? PocketTts)?.release()
            (oldSys as? SystemTts)?.release()
        }
    }
}
