package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.voice.asr.AsrDecoder
import com.prajanova.agent.voice.asr.RawResult
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.asr.SttModelException
import com.prajanova.agent.voice.asr.MoonshineStt
import com.prajanova.agent.voice.asr.Transcript
import com.prajanova.agent.voice.audio.MicException
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.SupertonicTts
import com.prajanova.agent.voice.tts.TtsGenerator
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class VoiceControllerTest {

    private class FakeModelStore(
        initial: Map<VoiceModelId, ModelState> = emptyMap(),
    ) : VoiceModelStore {
        private val flows = VoiceModelId.entries.associateWith {
            MutableStateFlow(initial[it] ?: ModelState.Missing)
        }

        override fun state(id: VoiceModelId): StateFlow<ModelState> = flows.getValue(id)

        override suspend fun ready(id: VoiceModelId): File? = (flows.getValue(id).value as? ModelState.Ready)?.dir

        fun set(id: VoiceModelId, state: ModelState) {
            flows.getValue(id).value = state
        }
    }

    private class FakeChatHost(
        initialSettings: LauncherSettings = LauncherSettings(),
    ) : VoiceChatHost {
        val settingsState = MutableStateFlow(initialSettings)
        override val speechTurns = MutableSharedFlow<SpeechTurnEvent>(extraBufferCapacity = 16)
        val channels = mutableMapOf<Long, Channel<String>>()
        val flows = mutableMapOf<Long, Flow<String>>()
        val submitted = mutableListOf<String>()
        val confirmed = mutableListOf<Pair<Long, String>>()
        val cancelled = mutableListOf<Pair<Long, String>>()
        val moreOnScreenTurns = mutableListOf<Long>()
        var visibleCard: VisibleVoiceCard? = null
        var confirmResult = true
        var nextTurnId = 1L

        override fun currentSettings(): LauncherSettings = settingsState.value
        override fun speechFlowFor(turnId: Long): Flow<String>? =
            flows[turnId] ?: channels[turnId]?.let { ch -> kotlinx.coroutines.flow.flow { for (s in ch) emit(s) } }
        override fun visibleVoiceCard(): VisibleVoiceCard? = visibleCard

        override fun submitFromVoice(text: String): Long {
            val id = nextTurnId++
            submitted += text
            channels[id] = Channel(Channel.UNLIMITED)
            speechTurns.tryEmit(SpeechTurnEvent(id, fromVoice = true))
            return id
        }

        fun sendReply(turnId: Long, text: String) {
            val ch = channels.getOrPut(turnId) { Channel(Channel.UNLIMITED) }
            ch.trySend(text)
            ch.close()
        }

        fun submitTyped(text: String, replyFlow: Flow<String>): Long {
            val id = nextTurnId++
            flows[id] = replyFlow
            speechTurns.tryEmit(SpeechTurnEvent(id, fromVoice = false))
            return id
        }

        override fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean {
            confirmed += turnId to expectedCardId
            return confirmResult
        }

        override fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean {
            cancelled += turnId to expectedCardId
            return true
        }

        override fun markMoreOnScreen(turnId: Long) {
            moreOnScreenTurns += turnId
        }
    }

    private class FakeMic : MicStream {
        var nextError: Throwable? = null
        override var aecActive: Boolean = false
        private val channels = ArrayDeque<Channel<FloatArray>>()
        @Volatile var latestChannel: Channel<FloatArray>? = null
        @Volatile var openCount = 0
        @Volatile var activeOpenCount = 0

        fun queueChannel(): Channel<FloatArray> = Channel<FloatArray>(Channel.UNLIMITED).also { channels.addLast(it) }

        override fun frames(): Flow<FloatArray> = flow {
            openCount++
            activeOpenCount++
            try {
                nextError?.let { throw it }
                val ch = if (channels.isNotEmpty()) channels.removeFirst() else Channel(Channel.UNLIMITED)
                latestChannel = ch
                for (frame in ch) emit(frame)
            } finally {
                activeOpenCount--
            }
        }

        fun emitSpeechAndSilence(
            ch: Channel<FloatArray> = latestChannel!!,
            speechFrames: Int = 4,
            // Enough trailing silence to end a turn at the longest listening sensitivity (PATIENT, 1600 ms).
            silenceFrames: Int = 50,
        ) {
            repeat(speechFrames) { ch.trySend(FloatArray(512) { 0.5f }) }
            repeat(silenceFrames) { ch.trySend(FloatArray(512) { 0f }) }
        }
    }

    private class FakeVad : VadEngine {
        override fun accept(samples: FloatArray): Boolean = samples.isNotEmpty() && samples[0] > 0.1f
        override fun reset() {}
    }

    private class FakeSink : AudioSink {
        @Volatile var stopped = false
        @Volatile var begins = 0
        @Volatile var released = false
        override fun begin(): Int {
            stopped = false
            return ++begins
        }
        override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
        override fun drain(epoch: Int) {}
        override fun stop() { stopped = true }
        override fun stop(epoch: Int) { stopped = true }
        override fun release() { released = true }
    }

    private class FakeTtsEngine(
        private val delayPerChunkMs: Long = 0L,
        private val gate: CompletableDeferred<Unit>? = null,
        private val emitBeforeGate: Boolean = false,
    ) : TtsEngine {
        override val sampleRate = 24000
        val spoken = CopyOnWriteArrayList<String>()

        override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
            spoken += text
            if (emitBeforeGate) {
                if (!onChunk(FloatArray(240) { 0.1f })) return
                gate?.await()
            } else {
                gate?.await()
                if (delayPerChunkMs > 0) kotlinx.coroutines.delay(delayPerChunkMs)
                if (!onChunk(FloatArray(240) { 0.1f })) return
            }
        }
    }

    private open class FakeFallback : VoiceFallback {
        private val _state = MutableStateFlow(VoiceUiState())
        override val state: StateFlow<VoiceUiState> = _state
        var listenCalls = 0
        var stopListenCalls = 0
        val spoken = mutableListOf<String>()
        var stopSpeakCalls = 0
        var lastOnPartial: ((String) -> Unit)? = null
        var lastOnResult: ((String) -> Unit)? = null
        var lastOnError: ((String) -> Unit)? = null

        override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {
            listenCalls++
            lastOnPartial = onPartial
            lastOnResult = onResult
            lastOnError = onError
            _state.value = _state.value.copy(listening = true)
        }

        fun deliverResult(text: String) {
            _state.value = _state.value.copy(listening = false)
            lastOnResult?.invoke(text)
        }

        override fun stopListening() {
            stopListenCalls++
            _state.value = _state.value.copy(listening = false)
        }

        override fun speak(text: String, onDone: (String?) -> Unit) {
            spoken += text
            _state.value = _state.value.copy(speaking = true)
            _state.value = _state.value.copy(speaking = false)
            onDone(null)
        }

        override fun stopSpeaking() {
            stopSpeakCalls++
            _state.value = _state.value.copy(speaking = false)
        }

        override fun shutdown() {}
    }

    private val dispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        tempDir = Files.createTempDirectory("voice-ctrl-test").toFile()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    private fun readyAllModels(): FakeModelStore = FakeModelStore(
        mapOf(
            VoiceModelId.VAD to ModelState.Ready(File(tempDir, "vad").apply { mkdirs() }),
            VoiceModelId.ASR_MOONSHINE_BASE_EN to ModelState.Ready(File(tempDir, "moonshine-base-en").apply { mkdirs() }),
            VoiceModelId.TTS_SUPERTONIC_EN to ModelState.Ready(File(tempDir, "supertonic-en").apply { mkdirs() }),
        ),
    )

    private fun TestScope.controller(
        models: FakeModelStore = readyAllModels(),
        host: VoiceChatHost = FakeChatHost(),
        mic: FakeMic = FakeMic(),
        sttFactory: (File) -> SpeechToText = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hello", "en")
            }
        },
        tts: TtsEngine = FakeTtsEngine(),
        ttsFactory: (File, Int, Float) -> TtsEngine = { _, _, _ -> tts },
        onListeningStarted: () -> Unit = {},
        sink: FakeSink = FakeSink(),
        fallback: FakeFallback = FakeFallback(),
        hasPerm: () -> Boolean = { true },
        onRequestPerm: () -> Unit = {},
        uptimeMs: () -> Long = { testScheduler.currentTime },
    ): VoiceController = VoiceController(
        models = models,
        scope = backgroundScope,
        initialHost = host,
        vadFactory = { FakeVad() },
        sttFactory = sttFactory,
        ttsFactory = ttsFactory,
        audioSinkFactory = { sink },
        micFactory = { _, _ -> mic },
        fallback = fallback,
        hasMicPermission = hasPerm,
        requestMicPermission = onRequestPerm,
        uptimeMs = uptimeMs,
        synthDispatcher = dispatcher,
        audioDispatcher = dispatcher,
        vadDispatcher = dispatcher,
        clockMs = { testScheduler.currentTime },
        onListeningStarted = onListeningStarted,
    )

    @Test
    fun previewVoiceUsesTheSettingsItIsGivenWhileSettingsIsOpenAndNoHostIsAttached() = runTest(dispatcher) {
        val host = FakeChatHost()
        val tts = FakeTtsEngine()
        val created = mutableListOf<Pair<Int, Float>>()
        val vc = controller(host = host, tts = tts, ttsFactory = { _, id, speed -> created += id to speed; tts })
        // Settings replaces the home screen, so HomeScreen detaches the host while the preview button is used.
        vc.detach(host)

        vc.previewVoice(LauncherSettings(voiceSpeakerId = 5, voiceSpeed = 1.2f))
        runCurrent()

        assertEquals(listOf(5 to 1.2f), created)
        assertEquals(
            listOf("Here's how I'll sound.", "I'll pause between sentences, like this."),
            tts.spoken.toList(),
        )
    }

    @Test
    fun changingVoiceBetweenPreviewsDoesNotReloadTheSupertonicModel() = runTest(dispatcher) {
        var modelLoads = 0
        val speakersUsed = mutableListOf<Int>()
        val gen = object : TtsGenerator {
            override val sampleRate = 24000
            override val numSpeakers = 10
            override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
                speakersUsed += speakerId
                onChunk(FloatArray(240) { 0.1f })
            }
            override fun release() {}
        }
        val vc = controller(ttsFactory = { dir, id, speed ->
            SupertonicTts(dir, id, speed, dispatcher) { _ -> modelLoads++; gen }
        })

        vc.previewVoice(LauncherSettings(voiceSpeakerId = 1)); runCurrent()
        vc.previewVoice(LauncherSettings(voiceSpeakerId = 5, voiceSpeed = 1.2f)); runCurrent()

        assertEquals("the voice model must load once, not on every voice change", 1, modelLoads)
        // two sentences per preview: the first preview used speaker 1, the second speaker 5
        assertEquals(listOf(1, 1, 5, 5), speakersUsed)
    }

    @Test
    fun startingToListenAsksForTheLanguageModelToLoadWhileTheUserIsStillTalking() = runTest(dispatcher) {
        var asked = 0
        val vc = controller(onListeningStarted = { asked++ })

        vc.tapMic(); runCurrent()

        assertEquals(1, asked)
    }

    @Test
    fun startingToListenLoadsSupertonicInTheBackgroundBeforeAnyReplyExists() = runTest(dispatcher) {
        var modelLoads = 0
        val gen = object : TtsGenerator {
            override val sampleRate = 24000
            override val numSpeakers = 10
            override fun generate(text: String, speakerId: Int, speed: Float, onChunk: (FloatArray) -> Boolean) {
                onChunk(FloatArray(240) { 0.1f })
            }
            override fun release() {}
        }
        val vc = controller(ttsFactory = { dir, id, speed ->
            SupertonicTts(dir, id, speed, dispatcher) { _ -> modelLoads++; gen }
        })

        vc.tapMic(); runCurrent()

        assertEquals("the voice model should be loaded while the user is still talking", 1, modelLoads)
        vc.tapMic(); runCurrent()
        assertEquals(1, modelLoads)
    }

    @Test
    fun tapToListeningToSpeechToThinkingToSpeakingToIdle() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val ttsGate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = ttsGate)
        val vc = controller(host = host, mic = mic, tts = tts)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        val ch = mic.queueChannel()
        vc.tapMic()
        runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        mic.emitSpeechAndSilence(ch)
        runCurrent()
        assertEquals(listOf("hello"), host.submitted)
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.sendReply(1L, "Hi there.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        ttsGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Hi there."), tts.spoken)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun hangoverCallsOnSpeechEndingAndReusesLastPartialWithoutExtraDecode() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var decodeCalls = 0
        val stt = object : SpeechToText {
            override suspend fun transcribe(audio: FloatArray, sampleRate: Int): Transcript {
                decodeCalls++
                return Transcript("yes", "en")
            }
        }
        val vc = controller(host = host, mic = mic, sttFactory = { _ -> stt })
        val ch = mic.queueChannel()
        vc.tapMic()
        runCurrent()

        // 3 speech frames -> SpeechStart & partial decode #1, then 50 silence frames -> SpeechEnding + SpeechEnd.
        // Because nothing new was spoken after the partial, finish() must reuse it without a 2nd decode.
        mic.emitSpeechAndSilence(ch, speechFrames = 3, silenceFrames = 50)
        runCurrent()

        assertEquals(listOf("yes"), host.submitted)
        assertEquals(1, decodeCalls)
    }

    @Test
    fun moonshineSttCreatedLazilyAndRecreatedOnModelChangeOrUnusable() = runTest(dispatcher) {
        val models = readyAllModels()
        val host = FakeChatHost()
        val mic = FakeMic()
        val createdDirs = mutableListOf<File>()
        val decodersReleased = mutableListOf<String>()
        var failNextCreate = false
        val sttFactory: (File) -> SpeechToText = { dir ->
            createdDirs += dir
            MoonshineStt(dir, 1, dispatcher) { _, _ ->
                if (failNextCreate) throw SttModelException("corrupt", null)
                object : AsrDecoder {
                    override fun decode(audio: FloatArray, sampleRate: Int) = RawResult("ok", "en")
                    override fun release() { decodersReleased += dir.name }
                }
            }
        }
        val vc = controller(models = models, host = host, mic = mic, sttFactory = sttFactory)
        // Not created on construction
        assertTrue(createdDirs.isEmpty())

        // First mic use creates MoonshineStt lazily
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertEquals(listOf("moonshine-base-en"), createdDirs.map { it.name })

        // Replace model dir -> old MoonshineStt released, next mic use creates from new dir
        val nextDir = File(tempDir, "moonshine-base-en-v2").apply { mkdirs() }
        models.set(VoiceModelId.ASR_MOONSHINE_BASE_EN, ModelState.Ready(nextDir))
        runCurrent()
        assertEquals(listOf("moonshine-base-en"), decodersReleased)

        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        assertEquals(listOf("moonshine-base-en", "moonshine-base-en-v2"), createdDirs.map { it.name })

        // If MoonshineStt hits SttModelException (!isUsable), it is dropped and recreated on next use
        models.set(VoiceModelId.ASR_MOONSHINE_BASE_EN, ModelState.Missing)
        runCurrent()
        assertEquals(listOf("moonshine-base-en", "moonshine-base-en-v2"), decodersReleased)
        models.set(VoiceModelId.ASR_MOONSHINE_BASE_EN, ModelState.Ready(nextDir))
        runCurrent()

        failNextCreate = true
        val ch3 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch3); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        failNextCreate = false
        val ch4 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch4); runCurrent()
        assertEquals(4, createdDirs.size)
    }

    @Test
    fun handsFreeLoopsOnSpeechWithin6SecondsAndTimesOutToIdle() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true, voiceHandsFree = true))
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        // Turn 1: speak -> reply -> enters hands-free Listening
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Answer one.")
        runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Speech within 6 s (at +2000 ms) continues loop
        advanceTimeBy(2000); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hello", "hello"), host.submitted)
        host.sendReply(2L, "Answer two.")
        runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // No speech for 6000 ms -> times out to Idle
        mic.latestChannel?.trySend(FloatArray(512) { 0f })
        advanceTimeBy(6000); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun bargeInStopsPlayerAndStartsListening() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = gate)
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = tts, sink = sink)

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Speaking something long.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        // Barge-in stops TTS and transitions to Listening
        vc.bargeIn()
        runCurrent()
        assertTrue(sink.stopped)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        gate.complete(Unit)
        runCurrent()
    }

    /**
     * The assistant is mid-reply with its audio still playing; [micLevel] is what the mic then hears, as speech,
     * for [frames] frames after the opening moments of playback. Returns whether the assistant was interrupted.
     */
    private suspend fun TestScope.interruptedBy(micLevel: Float, frames: Int): Boolean {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = gate, emitBeforeGate = true)
        val drainStarted = java.util.concurrent.CountDownLatch(1)
        val drainRelease = java.util.concurrent.CountDownLatch(1)
        val sink = object : AudioSink {
            @Volatile var stopped = false
            @Volatile var begins = 0
            override fun begin(): Int {
                stopped = false
                return ++begins
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {
                drainStarted.countDown()
                drainRelease.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            override fun stop() {
                if (drainStarted.count == 0L) {
                    stopped = true
                    drainRelease.countDown()
                }
            }
            override fun stop(epoch: Int) { stop() }
            override fun release() {}
        }
        val vc = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host,
            vadFactory = { FakeVad() },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hello", "en")
                }
            },
            ttsFactory = { _, _, _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = null,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Long reply.")
        runCurrent()
        // Block rather than suspend: suspending lets runTest skip virtual time, which fades the output level to 0.
        assertTrue(drainStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        // Real frames flow from the moment playback starts, so the gate sees the assistant's output level.
        val speakingMic = mic.latestChannel!!
        repeat(8) { speakingMic.trySend(FloatArray(512) { 0f }) }
        runCurrent()
        advanceTimeBy(BargeInGate.GRACE_MS + 100)
        repeat(frames) { speakingMic.trySend(FloatArray(512) { micLevel }) }
        runCurrent()
        val interrupted = sink.stopped
        if (interrupted) assertEquals(VoicePhase.Listening, vc.phase.value) else assertEquals(VoicePhase.Speaking, vc.phase.value)
        gate.complete(Unit)
        runCurrent()
        return interrupted
    }

    @Test
    fun speechClearlyLouderThanTheAssistantInterruptsIt() = runTest(dispatcher) {
        assertTrue(interruptedBy(micLevel = 0.6f, frames = BargeInGate.FRAMES_NEEDED + 1))
    }

    @Test
    fun theAssistantHearingItselfDoesNotInterruptIt() = runTest(dispatcher) {
        // The voice detector hears speech, but the mic is only about as loud as the assistant's own output (0.1),
        // for as long as the gate's memory of that output lasts.
        assertFalse(interruptedBy(micLevel = 0.12f, frames = 10))
    }

    @Test
    fun spokenYesApprovesVoiceConfirmableCardAfter600msGuard() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var replyText = "yes do it"
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "en")
            }
        })

        // Guard not elapsed (< 600ms): must NOT approve
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 7L, cardId = "c1", shownAtMs = 0L, voiceConfirmable = true)
        val chTooSoon = mic.queueChannel()
        vc.tapMic(); runCurrent()
        advanceTimeBy(100)
        mic.emitSpeechAndSilence(chTooSoon, speechFrames = 3, silenceFrames = 50)
        runCurrent()
        assertTrue(host.confirmed.isEmpty())

        // After 600ms guard: "yes do it" approves that card
        advanceTimeBy(600)
        val chOk = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(chOk); runCurrent()
        assertEquals(listOf(7L to "c1"), host.confirmed)
        assertTrue(host.submitted.isEmpty())
    }

    @Test
    fun spokenNoCancelsCardAndAmbiguousDoesNothing() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var transcript = "yes maybe"
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(transcript, "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 5L, cardId = "c5", shownAtMs = 0L, voiceConfirmable = true)

        // Ambiguous -> no action
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.cancelled.isEmpty())
        assertTrue(host.submitted.isEmpty())

        // Clear no -> cancels card
        transcript = "no"
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        assertEquals(listOf(5L to "c5"), host.cancelled)
    }

    @Test
    fun spokenYesWithTapOnlyCardIsNotApprovedAndSpeaksTapMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Other(turnId = 9L, cardId = "p1", shownAtMs = 0L)

        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch); runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.submitted.isEmpty())
        assertEquals(listOf("This one needs a tap."), tts.spoken)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun spokenYesWithChooseContactOrNonVoiceConfirmableIsNeverApproved() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes do it", "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Other(turnId = 3L, cardId = "choose1", shownAtMs = 0L)
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertTrue(host.confirmed.isEmpty())

        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 4L, cardId = "c-no-voice", shownAtMs = 0L, voiceConfirmable = false)
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        assertTrue(host.confirmed.isEmpty())
    }

    @Test
    fun cardChangingMidUtteranceApprovesNothing() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 1L, cardId = "card-A", shownAtMs = 0L, voiceConfirmable = true)

        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()
        // SpeechStart captures "card-A"
        repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
        runCurrent()
        // Card changes mid-utterance to "card-B"!
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 2L, cardId = "card-B", shownAtMs = 0L, voiceConfirmable = true)
        repeat(50) { ch.trySend(FloatArray(512) { 0f }) }
        runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.submitted.isEmpty())
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun emptyTranscriptShowsDidntCatchThatAndReturnsIdle() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("   ", "")
            }
        })
        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch); runCurrent()

        assertTrue(host.submitted.isEmpty())
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertTrue(vc.message.value?.contains("catch", ignoreCase = true) == true)
    }

    @Test
    fun permissionDeniedAndMicBusyGoIdleWithMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var granted = false
        var permRequested = 0
        val vc = controller(
            host = host,
            mic = mic,
            hasPerm = { granted },
            onRequestPerm = { permRequested++ },
        )

        vc.tapMic(); runCurrent()
        assertEquals(1, permRequested)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        vc.onMicPermissionResult(false); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertTrue(vc.message.value?.contains("permission", ignoreCase = true) == true)

        granted = true
        mic.nextError = MicException.MicBusy()
        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertTrue(vc.message.value?.contains("another app", ignoreCase = true) == true)

        mic.nextError = MicException.Silenced()
        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertTrue(vc.message.value?.contains("silenced", ignoreCase = true) == true)
    }

    @Test
    fun backgroundStopsListeningAndSpeaking() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = FakeTtsEngine(gate = gate), sink = sink)

        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        vc.onAppBackground(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // Cannot start listening while backgrounded
        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // Foreground re-enables mic; background during Speaking stops sink
        vc.onAppForeground(); runCurrent()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Hello.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        vc.onAppBackground(); runCurrent()
        assertTrue(sink.stopped)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        gate.complete(Unit)
        ch.close()
    }

    @Test
    fun noModelsUsesSystemVoiceFallbackAndShowsOneTimeHint() = runTest(dispatcher) {
        val models = FakeModelStore() // all Missing
        val host = FakeChatHost()
        val fallback = FakeFallback()
        val vc = controller(models = models, host = host, fallback = fallback)

        vc.tapMic(); runCurrent()
        assertEquals(1, fallback.listenCalls)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals("Download better voice in Settings", vc.message.value)

        fallback.deliverResult("what time is it")
        runCurrent()
        assertEquals(listOf("what time is it"), host.submitted)
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.sendReply(1L, "It is noon.")
        runCurrent()
        assertEquals(listOf("It is noon."), fallback.spoken)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun typedTurnIsAlwaysSilent() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true))
        val tts = FakeTtsEngine()
        controller(host = host, tts = tts)

        host.submitTyped("hi", flowOf("Silent reply."))
        runCurrent()
        assertTrue(tts.spoken.isEmpty())
    }

    @Test
    fun holdStartAndHoldEndTranscribesPushToTalk() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("open camera", "en")
            }
        })
        val ch = mic.queueChannel()
        vc.holdStart(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // User speaks without 700 ms trailing silence, then releases hold
        repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
        runCurrent()
        vc.holdEnd(); runCurrent()

        assertEquals(listOf("open camera"), host.submitted)
    }

    @Test
    fun cardAppears50msBeforeSpeechStartIsNotApprovedAndShowsTapCardMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()

        // Card appears at t = 1000 ms, SpeechStart happens 50 ms later at t = 1050 ms
        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 3L, cardId = "c-50ms", shownAtMs = 1000L, voiceConfirmable = true)
        advanceTimeBy(50)
        mic.emitSpeechAndSilence(ch); runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.submitted.isEmpty())
        assertEquals("Tap the card", vc.message.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun fallbackPathUsesMicTapTimeFor600msGuard() = runTest(dispatcher) {
        val models = FakeModelStore() // fallback
        val host = FakeChatHost()
        val fallback = FakeFallback()
        val vc = controller(models = models, host = host, fallback = fallback)

        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 8L, cardId = "c-fb", shownAtMs = 0L, voiceConfirmable = true)

        // Tap at t = 200 ms (< 600 ms) even though result arrives later at t = 1000 ms -> not approved
        advanceTimeBy(200)
        vc.tapMic(); runCurrent()
        advanceTimeBy(800)
        fallback.deliverResult("yes")
        runCurrent()
        assertTrue(host.confirmed.isEmpty())
        assertEquals("Tap the card", vc.message.value)

        // Tap at t = 1700 ms (>= 600 ms) -> approved
        advanceTimeBy(700)
        vc.tapMic(); runCurrent()
        fallback.deliverResult("yes")
        runCurrent()
        assertEquals(listOf(8L to "c-fb"), host.confirmed)
    }

    @Test
    fun permissionDialogPauseKeepsPendingModeAndResumesToListeningOnGrant() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var granted = false
        var permRequests = 0
        val vc = controller(
            host = host,
            mic = mic,
            hasPerm = { granted },
            onRequestPerm = { permRequests++ },
        )

        // Tap -> permission dialog pauses activity -> granted while paused -> resume -> Listening
        vc.tapMic(); runCurrent()
        assertEquals(1, permRequests)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        vc.onAppBackground(); runCurrent()
        granted = true
        vc.onMicPermissionResult(true); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        vc.onAppForeground(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
    }

    @Test
    fun bargeInMonitorDoesNotOpenMicWhileWaitingForAudioToPlay() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val ttsGate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = ttsGate)
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = tts, sink = sink)

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(1, mic.openCount)

        // Text arrives, but TTS synthesis hasn't written audio yet -> mic must NOT open
        host.sendReply(1L, "Wait before audio.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)
        assertEquals(1, mic.openCount)

        ttsGate.complete(Unit)
        runCurrent()
    }

    @Test
    fun tapAndBargeInSessionsTimeOutToIdleAfter7SecondsOfNoSpeech() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        // TAP session times out after 7000 ms of no speech
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        ch1.trySend(FloatArray(512) { 0f })
        advanceTimeBy(6999); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        advanceTimeBy(1); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // Barge-in session also times out after 7000 ms of no speech
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        val ttsGate = CompletableDeferred<Unit>()
        val vc2 = controller(host = host, mic = mic, tts = FakeTtsEngine(gate = ttsGate))
        val ch3 = mic.queueChannel()
        vc2.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch3); runCurrent()
        host.sendReply(2L, "Speaking now.")
        runCurrent()
        vc2.bargeIn(); runCurrent()
        assertEquals(VoicePhase.Listening, vc2.phase.value)
        advanceTimeBy(7000); runCurrent()
        assertEquals(VoicePhase.Idle, vc2.phase.value)
        ttsGate.complete(Unit)
    }

    @Test
    fun spokenConfirmWithin1000msAfterTtsStoppedIsIgnoredUnlessAecActive() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true, voiceHandsFree = false))
        val mic = FakeMic()
        var replyText = "hello"
        val vc = controller(
            host = host,
            mic = mic,
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "en")
                }
            },
        )

        // Speak a turn so TTS runs and stops
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Done.")
        runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // Card appears, user/echo speaks "yes" 300 ms after TTS stopped with aecActive=false -> ignored + "Tap the card"
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 2L, cardId = "c-aec", shownAtMs = testScheduler.currentTime, voiceConfirmable = true)
        replyText = "yes"
        advanceTimeBy(700) // card armed (> 600 ms), still within 1000 ms of TTS? Wait: advance 700 from TTS stop = 700 ms < 1000 ms!
        val chNoAec = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(chNoAec); runCurrent()
        assertTrue(host.confirmed.isEmpty())
        assertEquals("Tap the card", vc.message.value)

        // With aecActive = true within 1000 ms -> allowed!
        mic.aecActive = true
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 3L, cardId = "c-aec2", shownAtMs = 0L, voiceConfirmable = true)
        val chAec = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(chAec); runCurrent()
        assertEquals(listOf(3L to "c-aec2"), host.confirmed)
    }

    @Test
    fun vadAndDetectorRunOffMainThreadAndSileroVadInstanceIsCachedAndResetPerSession() = runTest(dispatcher) {
        val models = readyAllModels()
        val host = FakeChatHost()
        val mic = FakeMic()
        var vadCreated = 0
        var vadResets = 0
        val acceptThreads = CopyOnWriteArrayList<String>()
        val mainName = Thread.currentThread().name

        val vc = VoiceController(
            models = models,
            scope = backgroundScope,
            initialHost = host,
            vadFactory = {
                vadCreated++
                object : VadEngine, AutoCloseable {
                    override fun accept(samples: FloatArray): Boolean {
                        acceptThreads += Thread.currentThread().name
                        return samples.isNotEmpty() && samples[0] > 0.1f
                    }
                    override fun reset() { vadResets++ }
                    override fun close() {}
                }
            },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("ok", "en")
                }
            },
            ttsFactory = { _, _, _ -> FakeTtsEngine() },
            audioSinkFactory = { FakeSink() },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1)
        // Wait for Default dispatcher thread to deliver frames
        kotlinx.coroutines.withContext(Dispatchers.Default) { kotlinx.coroutines.delay(50) }
        runCurrent()

        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2)
        kotlinx.coroutines.withContext(Dispatchers.Default) { kotlinx.coroutines.delay(50) }
        runCurrent()

        assertEquals(1, vadCreated)
        assertTrue("Expected VAD reset per session, got $vadResets", vadResets >= 2)
        assertTrue(acceptThreads.isNotEmpty())
        assertTrue("VAD ran on main thread: $acceptThreads", acceptThreads.all { it != mainName })
    }

    @Test
    fun throwableInListenJobAndSpeakJobRecoversToIdleWithMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        mic.nextError = AssertionError("boom listen")
        val vc = controller(host = host, mic = mic)

        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals("boom listen", vc.message.value)

        // Throwable in speakJob (e.g. ttsFactory throws Error)
        val host2 = FakeChatHost(LauncherSettings(voiceReply = true))
        val mic2 = FakeMic()
        val vc2 = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host2,
            vadFactory = { FakeVad() },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hi", "en")
                }
            },
            ttsFactory = { _, _, _ -> throw AssertionError("boom speak") },
            audioSinkFactory = { FakeSink() },
            micFactory = { _, _ -> mic2 },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = dispatcher,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )
        val ch2 = mic2.queueChannel()
        vc2.tapMic(); runCurrent()
        mic2.emitSpeechAndSilence(ch2); runCurrent()
        host2.sendReply(1L, "Speak me.")
        runCurrent()
        assertEquals(VoicePhase.Idle, vc2.phase.value)
        assertEquals("boom speak", vc2.message.value)
    }

    @Test
    fun holdToTalkWorksOnFallbackPath() = runTest(dispatcher) {
        val models = FakeModelStore()
        val host = FakeChatHost()
        val fallback = FakeFallback()
        val vc = controller(models = models, host = host, fallback = fallback)

        vc.holdStart(); runCurrent()
        assertEquals(1, fallback.listenCalls)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        vc.holdEnd(); runCurrent()
        assertEquals(1, fallback.stopListenCalls)

        fallback.deliverResult("set a timer")
        runCurrent()
        assertEquals(listOf("set a timer"), host.submitted)
    }

    @Test
    fun fallbackSpeakErrorSetsMessageAndReturnsToIdle() = runTest(dispatcher) {
        val models = FakeModelStore()
        val host = FakeChatHost()
        val fallback = object : FakeFallback() {
            override fun speak(text: String, onDone: (String?) -> Unit) {
                onDone("Fallback TTS failed")
            }
        }
        val vc = controller(models = models, host = host, fallback = fallback)

        vc.tapMic(); runCurrent()
        fallback.deliverResult("hello")
        runCurrent()
        host.sendReply(1L, "Hi.")
        runCurrent()

        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals("Fallback TTS failed", vc.message.value)
    }

    @Test
    fun pendingVoiceTurnIdIsSetBeforeConfirmFromVoiceAndClearedIfFalse() = runTest(dispatcher) {
        var sawTurnDuringConfirm = false
        val host = FakeChatHost()
        val mic = FakeMic()
        var replyText = "yes"
        lateinit var vc: VoiceController
        val checkingHost = object : VoiceChatHost {
            override fun currentSettings() = host.currentSettings()
            override val speechTurns get() = host.speechTurns
            override fun speechFlowFor(turnId: Long) = host.speechFlowFor(turnId)
            override fun visibleVoiceCard() = host.visibleVoiceCard()
            override fun submitFromVoice(text: String) = host.submitFromVoice(text)
            override fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean {
                // Simulate synchronous emission of speechTurns during confirmFromVoice
                host.speechTurns.tryEmit(SpeechTurnEvent(turnId, fromVoice = true))
                sawTurnDuringConfirm = true
                return host.confirmFromVoice(turnId, expectedCardId)
            }
            override fun cancelFromVoice(turnId: Long, expectedCardId: String) = host.cancelFromVoice(turnId, expectedCardId)
            override fun markMoreOnScreen(turnId: Long) = host.markMoreOnScreen(turnId)
        }
        vc = controller(
            host = checkingHost,
            mic = mic,
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "en")
                }
            },
        )
        advanceTimeBy(1000)

        // When confirmFromVoice returns false, pendingVoiceTurnId must be cleared so late turn events don't speak
        host.confirmResult = false
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 11L, cardId = "c-false", shownAtMs = 0L, voiceConfirmable = true)
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertTrue(sawTurnDuringConfirm)

        // Even if a voice turn event arrives for turn 11 later, it must NOT speak because pendingVoiceTurnId was cleared
        host.channels[11L] = Channel<String>(Channel.UNLIMITED).apply { trySend("Should not speak"); close() }
        host.speechTurns.tryEmit(SpeechTurnEvent(11L, fromVoice = true))
        runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun droppedSpeechShowsFeedbackMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var transcript = "yes maybe"
        val vc = controller(
            host = host,
            mic = mic,
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(transcript, "en")
                }
            },
        )
        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 1L, cardId = "c1", shownAtMs = 0L, voiceConfirmable = true)

        // Ambiguous while card is visible -> "Say that again"
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertEquals("Say that again", vc.message.value)

        // Card changes mid-utterance -> "Tap the card"
        transcript = "yes"
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        repeat(4) { ch2.trySend(FloatArray(512) { 0.5f }) }
        runCurrent()
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 2L, cardId = "c2", shownAtMs = 0L, voiceConfirmable = true)
        repeat(50) { ch2.trySend(FloatArray(512) { 0f }) }
        runCurrent()
        assertEquals("Tap the card", vc.message.value)
    }

    @Test
    fun spokenConfirmParseTableDriven() {
        val cases = listOf(
            "yes but wait" to null,
            "no yes" to null,
            "yes no" to null,
            "Thank you." to null,
            "you" to null,
            "Ha ha" to null,
            "Ha." to null,
            "haan" to null,
            "yes." to SpokenDecision.YES,
            "Yes, do it" to SpokenDecision.YES,
            "yeah" to SpokenDecision.YES,
            "cancel" to SpokenDecision.NO,
        )
        for ((input, expected) in cases) {
            assertEquals("Failed for input: \"$input\"", expected, SpokenConfirm.parse(input))
        }
    }

    @Test
    fun bargeInMonitorDoesNotCreateStt() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true))
        var sttCreations = 0
        val ttsGate = CompletableDeferred<Unit>()
        val tts = object : TtsEngine {
            override val sampleRate = 24000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                if (!onChunk(FloatArray(240) { 0.1f })) return
                ttsGate.await()
            }
        }
        val vc = controller(
            host = host,
            tts = tts,
            sttFactory = { _ ->
                sttCreations++
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "")
                }
            },
        )

        vc.readAloud("Read this aloud.")
        runCurrent()

        assertEquals(0, sttCreations)
        ttsGate.complete(Unit)
        runCurrent()
    }

    @Test
    fun bargeInMonitorClosesMicWhileWaitingOnOpenFlowAndRestartsOnMoreText() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val firstDrainStarted = java.util.concurrent.CountDownLatch(1)
        val releaseFirstDrain = java.util.concurrent.CountDownLatch(1)
        val secondDrainStarted = java.util.concurrent.CountDownLatch(1)
        val releaseSecondDrain = java.util.concurrent.CountDownLatch(1)
        val drainCalls = java.util.concurrent.atomic.AtomicInteger(0)
        val gatingSink = object : AudioSink {
            @Volatile var begins = 0
            override fun begin(): Int = ++begins
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {
                when (drainCalls.incrementAndGet()) {
                    1 -> {
                        firstDrainStarted.countDown()
                        releaseFirstDrain.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                    2 -> {
                        secondDrainStarted.countDown()
                        releaseSecondDrain.await(2, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
            }
            override fun stop() {
                if (firstDrainStarted.count == 0L) releaseFirstDrain.countDown()
                if (secondDrainStarted.count == 0L) releaseSecondDrain.countDown()
            }
            override fun stop(epoch: Int) = stop()
            override fun release() {}
        }
        val vc = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host,
            vadFactory = { FakeVad() },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hello", "en")
                }
            },
            ttsFactory = { _, _, _ -> FakeTtsEngine() },
            audioSinkFactory = { gatingSink },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = null,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        val ch = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch); runCurrent()
        assertEquals(1, mic.openCount)
        assertEquals(0, mic.activeOpenCount)

        // Emit sentence 1 while keeping the turn's flow open (e.g., waiting on a card).
        val turnCh = host.channels.getValue(1L)
        turnCh.trySend("First sentence.\n")
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            assertTrue(firstDrainStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        }
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)
        assertEquals(2, mic.openCount)
        assertEquals(1, mic.activeOpenCount)

        // Sink finishes draining -> monitor must be cancelled and active mic count returns to 0.
        releaseFirstDrain.countDown()
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline && mic.activeOpenCount > 0) {
                kotlinx.coroutines.delay(5)
                runCurrent()
            }
        }
        runCurrent()
        assertEquals(0, mic.activeOpenCount)
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        // More text arrives -> monitor restarts.
        turnCh.trySend("Second sentence.\n")
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            assertTrue(secondDrainStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        }
        runCurrent()
        assertEquals(3, mic.openCount)
        assertEquals(1, mic.activeOpenCount)

        releaseSecondDrain.countDown()
        turnCh.close()
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline && vc.phase.value != VoicePhase.Idle) {
                kotlinx.coroutines.delay(5)
                runCurrent()
            }
        }
        runCurrent()
        assertEquals(0, mic.activeOpenCount)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun stalePermissionGrantAfter10SecondsDoesNotStartListening() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var granted = false
        val vc = controller(
            host = host,
            mic = mic,
            hasPerm = { granted },
            onRequestPerm = {},
        )

        // Case 1: user takes 15 s to read permission dialog before tapping Allow -> measured from grant time, so fresh!
        vc.tapMic(); runCurrent()
        advanceTimeBy(15_000)
        granted = true
        vc.onMicPermissionResult(true); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(1, mic.openCount)
        vc.stop(); runCurrent()

        // Case 2: paused 15 s before grant, then resumed 100 ms after grant -> fresh from grant time -> Listening
        granted = false
        vc.tapMic(); runCurrent()
        vc.onAppBackground(); runCurrent()
        advanceTimeBy(15_000)
        granted = true
        vc.onMicPermissionResult(true); runCurrent()
        advanceTimeBy(100)
        vc.onAppForeground(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(2, mic.openCount)
        vc.stop(); runCurrent()

        // Case 3: grant arrives while paused, then >= 10 s elapses AFTER grant before resume -> stale, ignored
        granted = false
        vc.tapMic(); runCurrent()
        vc.onAppBackground(); runCurrent()
        advanceTimeBy(2_000)
        granted = true
        vc.onMicPermissionResult(true); runCurrent()
        advanceTimeBy(10_000)
        vc.onAppForeground(); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(2, mic.openCount)
    }

    @Test
    fun holdToTalkDoesNotDropUtteranceWhenSpeechStartFrameIsStillBuffered() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val framesProcessed = java.util.concurrent.CountDownLatch(5)
        val vc = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host,
            vadFactory = {
                object : VadEngine {
                    override fun accept(samples: FloatArray): Boolean {
                        framesProcessed.countDown()
                        return samples.isNotEmpty() && samples[0] > 0.1f
                    }
                    override fun reset() {}
                }
            },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("open camera", "en")
                }
            },
            ttsFactory = { _, _, _ -> FakeTtsEngine() },
            audioSinkFactory = { FakeSink() },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = dispatcher,
            vadDispatcher = Dispatchers.Default,
            clockMs = { testScheduler.currentTime },
        )

        val ch = mic.queueChannel()
        vc.holdStart(); runCurrent()
        val openDeadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < openDeadline && mic.activeOpenCount == 0) {
            kotlinx.coroutines.withContext(Dispatchers.Default) { kotlinx.coroutines.delay(5) }
            runCurrent()
        }
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(1, mic.activeOpenCount)

        // Queue holdEnd() on Main BEFORE the producer emits SpeechStart into the flowOn buffer.
        vc.holdEnd()
        repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
        // 5th frame entering accept() guarantees SpeechStart was emitted and is buffered in flowOn.
        ch.trySend(FloatArray(512) { 0f })
        assertTrue(framesProcessed.await(2, java.util.concurrent.TimeUnit.SECONDS))

        // runCurrent() executes holdWatchJob first, cancelling captureJob while SpeechStart is still buffered.
        runCurrent()
        val deadline = System.nanoTime() + 2_000_000_000L
        while (System.nanoTime() < deadline && host.submitted.isEmpty()) {
            kotlinx.coroutines.withContext(Dispatchers.Default) { kotlinx.coroutines.delay(5) }
            runCurrent()
        }

        assertEquals(listOf("open camera"), host.submitted)
    }

    @Test
    fun talkModeEntersListeningAndContinuouslyLoopsWithout6sTimeoutBetweenTurns() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = false, voiceHandsFree = false))
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        vc.startTalkMode(); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Turn 1
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hello"), host.submitted)
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.sendReply(1L, "First answer.")
        runCurrent()
        assertEquals(listOf("First answer."), tts.spoken)
        // Immediately back to Listening in Talk mode (even with voiceReply/handsFree off!)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Wait 12 seconds (> 6s hands-free timeout, < 20s Talk silence timeout) -> still Listening!
        advanceTimeBy(12_000); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Turn 2
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hello", "hello"), host.submitted)
        host.sendReply(2L, "Second answer.")
        runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
    }

    @Test
    fun mutedTalkModeStaysOnWithoutListeningUntilUnmuted() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = false, voiceHandsFree = false))
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        vc.setMuted(true) // outside a loop: nothing
        assertFalse(vc.muted.value)

        vc.startTalkMode(); runCurrent()
        vc.setMuted(true); runCurrent()
        assertTrue(vc.muted.value)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(0, mic.activeOpenCount)

        // Longer than the 20 s Talk silence timeout: still in Talk mode, still not listening.
        advanceTimeBy(30_000); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        vc.setMuted(false); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hello"), host.submitted)

        vc.setMuted(true); runCurrent()
        vc.endTalkMode(); runCurrent()
        assertFalse(vc.muted.value)
    }

    @Test
    fun talkModeEndsAfter20SecondsOfSilence() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        vc.startTalkMode(); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        mic.latestChannel?.trySend(FloatArray(512) { 0f })
        advanceTimeBy(19_999); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        advanceTimeBy(1); runCurrent()
        assertFalse(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(0, mic.activeOpenCount)
    }

    @Test
    fun talkModeEndsOnExactEndPhrasesOnly() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var text = "please stop the timer"
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(text, "en")
            }
        })

        // Non-exact phrase does NOT end Talk mode
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("please stop the timer"), host.submitted)
        host.sendReply(1L, "Stopped timer.")
        runCurrent()
        assertTrue(vc.talkMode.value)

        // Each exact whole-utterance end phrase ends Talk mode without submitting
        for (phrase in listOf("stop", "Bye!", "goodbye.", "That's all")) {
            if (!vc.talkMode.value) {
                vc.startTalkMode(); runCurrent()
            }
            val beforeCount = host.submitted.size
            text = phrase
            mic.emitSpeechAndSilence(); runCurrent()
            assertFalse("Expected '$phrase' to end talk mode", vc.talkMode.value)
            assertEquals(VoicePhase.Idle, vc.phase.value)
            assertEquals("End phrase '$phrase' should not submit", beforeCount, host.submitted.size)
        }
    }

    @Test
    fun talkModeBargeInStopsSpeechAndContinuesTalkModeWith20sTimeout() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = gate)
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = tts, sink = sink)

        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Long talk reply.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        // Tap-to-interrupt (bargeIn) stops TTS and stays in Talk mode Listening
        vc.bargeIn(); runCurrent()
        assertTrue(sink.stopped)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Must NOT time out at 7s (single-question timeout); only at 20s
        advanceTimeBy(7_500); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        advanceTimeBy(12_500); runCurrent()
        assertFalse(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        gate.complete(Unit)
    }

    @Test
    fun talkModeBackgroundAndEndTalkModeStopMicAndSpeech() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = FakeTtsEngine(gate = gate), sink = sink)

        // 1. Background during Talk Listening stops mic and exits Talk mode
        vc.startTalkMode(); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.onAppBackground(); runCurrent()
        assertFalse(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(0, mic.activeOpenCount)

        // 2. Background during Talk Speaking stops sink and exits Talk mode
        vc.onAppForeground(); runCurrent()
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Talking now.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)
        vc.onAppBackground(); runCurrent()
        assertFalse(vc.talkMode.value)
        assertTrue(sink.stopped)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // 3. Explicit endTalkMode() stops mic and exits Talk mode
        vc.onAppForeground(); runCurrent()
        vc.startTalkMode(); runCurrent()
        assertTrue(vc.talkMode.value)
        vc.endTalkMode(); runCurrent()
        assertFalse(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(0, mic.activeOpenCount)
        gate.complete(Unit)
    }

    @Test
    fun bothSingleAndTalkModeSpeakOpeningTwoSentencesAndCueMoreOnScreen() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        val sevenSentences = "One. Two. Three. Four. Five. Six. Seven."
        val expected = listOf("One.", "Two.", VoiceController.MORE_ON_SCREEN)

        // Single-question mode: opening 2 sentences + cue
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, sevenSentences)
        runCurrent()
        assertEquals(expected, tts.spoken.toList())
        assertTrue(1L in host.moreOnScreenTurns)
        tts.spoken.clear()

        // Talk mode: opening 2 sentences + cue
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(2L, sevenSentences)
        runCurrent()
        assertEquals(expected, tts.spoken.toList())
        assertTrue(2L in host.moreOnScreenTurns)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun talkModePreservesSpokenConfirmSafetyRules() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Other(turnId = 9L, cardId = "p-risky", shownAtMs = 0L)
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.submitted.isEmpty())
        assertEquals(listOf("This one needs a tap."), tts.spoken.toList())
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun pocketEngineRecreatedWhenSpeakerOrSpeedSettingChanges() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true, voiceSpeakerId = 0, voiceSpeed = 1.0f))
        val created = mutableListOf<Pair<Int, Float>>()
        val tts = FakeTtsEngine()
        val mic = FakeMic()
        val vc = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host,
            vadFactory = { FakeVad() },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hi", "en")
                }
            },
            ttsFactory = { _, speakerId, speed ->
                created += speakerId to speed
                tts
            },
            audioSinkFactory = { FakeSink() },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = dispatcher,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        host.sendReply(1L, "First.")
        runCurrent()
        assertEquals(listOf(0 to 1.0f), created)

        host.settingsState.value = LauncherSettings(voiceReply = true, voiceSpeakerId = 3, voiceSpeed = 1.2f)
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        host.sendReply(2L, "Second.")
        runCurrent()
        assertEquals(listOf(0 to 1.0f, 3 to 1.2f), created)
        vc.shutdown()
    }

    @Test
    fun talkModeVadBargeInAndEmptyTranscriptStayInTalkModeUntil20sSilence() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var replyText = "   "
        val gate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = gate, emitBeforeGate = true)
        val drainStarted = java.util.concurrent.CountDownLatch(1)
        val drainRelease = java.util.concurrent.CountDownLatch(1)
        val gatingSink = object : AudioSink {
            @Volatile var stopped = false
            @Volatile var begins = 0
            override fun begin(): Int {
                stopped = false
                return ++begins
            }
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {
                drainStarted.countDown()
                drainRelease.await(2, java.util.concurrent.TimeUnit.SECONDS)
            }
            override fun drainKeepFocus(epoch: Int) = drain(epoch)
            override fun stop() {
                if (drainStarted.count == 0L) {
                    stopped = true
                    drainRelease.countDown()
                }
            }
            override fun stop(epoch: Int) = stop()
            override fun release() {}
        }
        val vc = VoiceController(
            models = readyAllModels(),
            scope = backgroundScope,
            initialHost = host,
            vadFactory = { FakeVad() },
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "en")
                }
            },
            ttsFactory = { _, _, _ -> tts },
            audioSinkFactory = { gatingSink },
            micFactory = { _, _ -> mic },
            fallback = FakeFallback(),
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = null,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )

        // Empty transcript keeps Talk mode open in Listening
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(host.submitted.isEmpty())
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Real question -> Speaking -> VAD speech triggers barge-in back to Talk mode Listening
        replyText = "hello"
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Long answer.")
        kotlinx.coroutines.withContext(Dispatchers.Default) {
            assertTrue(drainStarted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        }
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        advanceTimeBy(BargeInGate.GRACE_MS + 100)
        val speakingMic = mic.latestChannel!!
        repeat(BargeInGate.FRAMES_NEEDED + 1) { speakingMic.trySend(FloatArray(512) { 0.6f }) }
        runCurrent()
        assertTrue(gatingSink.stopped)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        gate.complete(Unit)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun talkModeEndsAfterThreeConsecutiveEmptyTranscripts() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var replyText = "   "
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "en")
            }
        })

        vc.startTalkMode(); runCurrent()
        // 2 empty transcripts -> stays in Talk listening
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals("Didn't catch that", vc.message.value)
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.talkMode.value)

        // 1 valid transcript resets the streak
        replyText = "hello"
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Hi.")
        runCurrent()
        assertTrue(vc.talkMode.value)

        // Now 3 consecutive empty transcripts end Talk mode
        replyText = ""
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.talkMode.value)
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.talkMode.value)
        mic.emitSpeechAndSilence(); runCurrent()

        assertFalse(vc.talkMode.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals("Didn't catch that", vc.message.value)
    }

    @Test
    fun fallbackTtsHonoursOpeningSentenceCap() = runTest(dispatcher) {
        val models = FakeModelStore() // fallback
        val host = FakeChatHost()
        val fallback = FakeFallback()
        val vc = controller(models = models, host = host, fallback = fallback)
        val seven = "One. Two. Three. Four. Five. Six. Seven."
        val expected = listOf("One. Two. ${VoiceController.MORE_ON_SCREEN}")

        // Single mode caps at opening 2 sentences + cue
        vc.tapMic(); runCurrent()
        fallback.deliverResult("one")
        runCurrent()
        host.sendReply(1L, seven)
        runCurrent()
        assertEquals(expected, fallback.spoken)
        assertTrue(1L in host.moreOnScreenTurns)
        fallback.spoken.clear()

        // Talk mode caps at opening 2 sentences + cue
        vc.startTalkMode(); runCurrent()
        fallback.deliverResult("two")
        runCurrent()
        host.sendReply(2L, seven)
        runCurrent()
        assertEquals(expected, fallback.spoken)
        assertTrue(2L in host.moreOnScreenTurns)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun thinkingTimeoutReturnsIdleInSingleModeAndRelistensInTalkMode() = runTest(dispatcher) {
        assertEquals(120_000L, VoiceController.THINKING_TIMEOUT_MS)
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        // Single mode: no stream arrives for 120 s -> Idle
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        advanceTimeBy(119_999); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        advanceTimeBy(1); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // Talk mode: no stream arrives for 120 s -> relistens in Talk mode
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        advanceTimeBy(119_999); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        advanceTimeBy(1); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun lateReplyAfterThinkingTimeoutIsSpokenInSingleAndTalkMode() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        // 1. Single mode: timeout at 120 s -> Idle, then slow reply arrives and is spoken
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        host.sendReply(1L, "Slow single reply.")
        runCurrent()
        assertEquals(listOf("Slow single reply."), tts.spoken)
        assertEquals(VoicePhase.Idle, vc.phase.value)

        // 2. Talk mode: timeout at 120 s -> Listening, then slow reply interrupts listening and is spoken
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        host.sendReply(2L, "Slow talk reply.")
        runCurrent()
        assertEquals(listOf("Slow single reply.", "Slow talk reply."), tts.spoken)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun delayedSpeechTurnEventAfterThinkingTimeoutIsStillSpoken() = runTest(dispatcher) {
        val backing = FakeChatHost()
        var allowFlow = false
        val delayedHost = object : VoiceChatHost {
            override fun currentSettings() = backing.currentSettings()
            override val speechTurns get() = backing.speechTurns
            override fun speechFlowFor(turnId: Long): Flow<String>? =
                if (allowFlow) backing.speechFlowFor(turnId) else null
            override fun visibleVoiceCard() = backing.visibleVoiceCard()
            override fun submitFromVoice(text: String) = backing.submitFromVoice(text)
            override fun confirmFromVoice(turnId: Long, expectedCardId: String) = backing.confirmFromVoice(turnId, expectedCardId)
            override fun cancelFromVoice(turnId: Long, expectedCardId: String) = backing.cancelFromVoice(turnId, expectedCardId)
            override fun markMoreOnScreen(turnId: Long) = backing.markMoreOnScreen(turnId)
        }
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = delayedHost, mic = mic, tts = tts)

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        allowFlow = true
        backing.sendReply(1L, "Delayed turn event reply.")
        backing.speechTurns.tryEmit(SpeechTurnEvent(1L, fromVoice = true))
        runCurrent()
        assertEquals(listOf("Delayed turn event reply."), tts.spoken)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun newVoiceTurnOrExplicitStopAfterThinkingTimeoutClearsOldTurn() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        // Single mode: timeout at 120 s -> start new voice turn -> old reply ignored, new reply spoken
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(VoicePhase.Idle, vc.phase.value)

        vc.tapMic(); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        // Starting a new voice turn immediately clears the old id, even before turn 2 is submitted
        host.sendReply(1L, "Stale during listening.")
        runCurrent()
        assertTrue(tts.spoken.isEmpty())
        assertEquals(VoicePhase.Listening, vc.phase.value)

        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.sendReply(2L, "Fresh single reply.")
        runCurrent()
        assertEquals(listOf("Fresh single reply."), tts.spoken)

        // Talk mode: timeout at 120 s -> speak new turn -> old reply ignored, new reply spoken
        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)

        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        host.sendReply(3L, "Stale talk reply.")
        runCurrent()
        assertEquals(listOf("Fresh single reply."), tts.spoken)

        host.sendReply(4L, "Fresh talk reply.")
        runCurrent()
        assertEquals(listOf("Fresh single reply.", "Fresh talk reply."), tts.spoken)
        vc.endTalkMode(); runCurrent()

        // Explicit stop after single-mode timeout and endTalkMode after Talk-mode timeout clear old turn
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        vc.stop(); runCurrent()
        host.sendReply(5L, "Stopped reply.")
        runCurrent()
        assertEquals(listOf("Fresh single reply.", "Fresh talk reply."), tts.spoken)

        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        advanceTimeBy(120_000); runCurrent()
        vc.endTalkMode(); runCurrent()
        host.sendReply(6L, "Ended talk reply.")
        runCurrent()
        assertEquals(listOf("Fresh single reply.", "Fresh talk reply."), tts.spoken)
    }

    @Test
    fun tapMicInThinkingCancelsPendingTurnAndStartsListening() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        vc.startTalkMode(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        // Tapping orb (tapMic) during Thinking cancels waiting for turn 1 and starts Listening
        vc.tapMic(); runCurrent()
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // Late reply from cancelled turn 1 does not interrupt Listening or speak
        host.sendReply(1L, "Too late.")
        runCurrent()
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertTrue(tts.spoken.isEmpty())
        vc.endTalkMode(); runCurrent()
    }

    @Test
    fun replyStartingWithListSpeaksOnlyAllOnScreenLine() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "- First item\n- Second item\n- Third item")
        runCurrent()

        assertEquals(listOf(VoiceController.ALL_ON_SCREEN), tts.spoken.toList())
        assertTrue(1L in host.moreOnScreenTurns)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun bubbleConversationRelistensAfterReply() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts)

        vc.onAppBackground(); runCurrent()
        vc.startBubbleConversation(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)

        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hello"), host.submitted)
        host.sendReply(1L, "Hi there.")
        runCurrent()

        assertEquals(listOf("Hi there."), tts.spoken.toList())
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun bubbleConversationRelistensWhenTurnSettlesWithoutSpeech() = runTest(dispatcher) {
        val host = object : VoiceChatHost by FakeChatHost(LauncherSettings(voiceReply = false)) {
            override fun speechFlowFor(turnId: Long): Flow<String>? = null
        }
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        vc.onAppBackground(); runCurrent()
        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        vc.onBubbleTurnSettled(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun turnSettledWhileReplyPendingStillSpeaks() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val ttsGate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = ttsGate)
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hi", "en")
            }
        })

        vc.onAppBackground(); runCurrent()
        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hi"), host.submitted)
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        vc.onBubbleTurnSettled(); runCurrent()
        host.sendReply(1L, "Hello back.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        ttsGate.complete(Unit)
        runCurrent()
        assertEquals(listOf("Hello back."), tts.spoken.toList())
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun turnSettledWithEmptyReplyRelistens() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hi", "en")
            }
        })

        vc.onAppBackground(); runCurrent()
        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(listOf("hi"), host.submitted)
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        vc.onBubbleTurnSettled(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        host.channels.getValue(1L).close()
        runCurrent()

        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun bubbleConversationEndsAfterSilence() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        assertEquals(12_000L, VoiceController.BUBBLE_SILENCE_TIMEOUT_MS)
        vc.startBubbleConversation(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        advanceTimeBy(VoiceController.BUBBLE_SILENCE_TIMEOUT_MS - 1); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        advanceTimeBy(1); runCurrent()
        assertFalse(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun bubbleConversationEndsOnStopPhrase() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("stop", "en")
            }
        })

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()

        assertTrue(host.submitted.isEmpty())
        assertFalse(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun bubbleConversationEndsAfterThreeEmpty() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en")
            }
        })

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        mic.emitSpeechAndSilence(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        mic.emitSpeechAndSilence(); runCurrent()

        assertFalse(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun bubbleModeKeepsConfirmChecks() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        // 1. Audio start before PERMISSION_ARM_MS has elapsed: confirmFromVoice must NOT be called.
        val shownAt = testScheduler.currentTime
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 7L, cardId = "c1", shownAtMs = shownAt, voiceConfirmable = true)
        vc.startBubbleConversation(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        mic.emitSpeechAndSilence(speechFrames = 3, silenceFrames = 50); runCurrent()
        assertTrue("yes before PERMISSION_ARM_MS must be refused", host.confirmed.isEmpty())
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        // 2. TTS just stopped with aecActive = false: confirmFromVoice must NOT be called during cooldown.
        advanceTimeBy(PERMISSION_ARM_MS + 1_000)
        mic.aecActive = false
        vc.speaker.lastTtsStoppedAtMs = testScheduler.currentTime
        mic.emitSpeechAndSilence(speechFrames = 3, silenceFrames = 50); runCurrent()
        assertTrue("yes during TTS cooldown without AEC must be refused", host.confirmed.isEmpty())
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun backgroundDoesNotEndBubbleConversation() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        vc.startBubbleConversation(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)

        vc.onAppBackground(); runCurrent()
        assertTrue(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(1, mic.activeOpenCount)

        // Tapping mic while listening in BUBBLE ends it.
        vc.tapMic(); runCurrent()
        assertFalse(vc.bubbleConversation.value)
        assertEquals(VoicePhase.Idle, vc.phase.value)
        assertEquals(0, mic.activeOpenCount)
    }

    @Test
    fun cardShownInBubbleConversationOpensListen() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic)

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)
        assertTrue(vc.speaker.pendingReplyJob?.isActive == true)

        host.visibleCard = VisibleVoiceCard.Confirm(
            turnId = 1L,
            cardId = "c1",
            shownAtMs = testScheduler.currentTime,
            voiceConfirmable = true,
        )
        vc.onBubbleCardShown(); runCurrent()

        assertEquals(VoicePhase.Listening, vc.phase.value)
        assertEquals(ListenMode.BUBBLE, vc.listener.activeListenMode)
        assertTrue(vc.speaker.pendingReplyJob?.isActive == true)
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun spokenNoOnCardCancelsInBubble() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("no", "en")
            }
        })

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.visibleCard = VisibleVoiceCard.Confirm(
            turnId = 1L,
            cardId = "c1",
            shownAtMs = testScheduler.currentTime,
            voiceConfirmable = true,
        )
        vc.onBubbleCardShown(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        mic.emitSpeechAndSilence(speechFrames = 3, silenceFrames = 50); runCurrent()

        assertEquals(listOf(1L to "c1"), host.cancelled)
        assertTrue(host.confirmed.isEmpty())
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun spokenYesOnTapOnlyCardDoesNotConfirm() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.visibleCard = VisibleVoiceCard.Confirm(
            turnId = 1L,
            cardId = "c-tap",
            shownAtMs = testScheduler.currentTime,
            voiceConfirmable = false,
        )
        vc.onBubbleCardShown(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        mic.emitSpeechAndSilence(speechFrames = 3, silenceFrames = 50); runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertEquals(listOf(VoiceController.TAP_REQUIRED_SPEECH), tts.spoken.toList())
        vc.endBubbleConversation(); runCurrent()
    }

    @Test
    fun spokenYesTooSoonDoesNotConfirm() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = { _ ->
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        vc.startBubbleConversation(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        host.visibleCard = VisibleVoiceCard.Confirm(
            turnId = 1L,
            cardId = "c1",
            shownAtMs = testScheduler.currentTime,
            voiceConfirmable = true,
        )
        vc.onBubbleCardShown(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        mic.emitSpeechAndSilence(speechFrames = 3, silenceFrames = 50); runCurrent()

        assertTrue(host.confirmed.isEmpty())
        vc.endBubbleConversation(); runCurrent()
    }
}
