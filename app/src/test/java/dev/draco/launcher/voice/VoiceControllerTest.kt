package dev.draco.launcher.voice

import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.voice.asr.AsrDecoder
import dev.draco.launcher.voice.asr.RawResult
import dev.draco.launcher.voice.asr.SpeechToText
import dev.draco.launcher.voice.asr.SttModelException
import dev.draco.launcher.voice.asr.Transcript
import dev.draco.launcher.voice.asr.WhisperStt
import dev.draco.launcher.voice.audio.MicException
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.models.VoiceModelStore
import dev.draco.launcher.voice.tts.AudioSink
import dev.draco.launcher.voice.tts.TtsEngine
import dev.draco.launcher.voice.vad.VadEngine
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
        val denied = mutableListOf<Pair<Long, String>>()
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

        override fun denyPermissionFromVoice(turnId: Long, expectedCardId: String): Boolean {
            denied += turnId to expectedCardId
            return true
        }

        override fun markMoreOnScreen(turnId: Long) {
            moreOnScreenTurns += turnId
        }
    }

    private class FakeMic {
        var nextError: Throwable? = null
        private val channels = ArrayDeque<Channel<FloatArray>>()
        @Volatile var latestChannel: Channel<FloatArray>? = null
        var openCount = 0

        fun queueChannel(): Channel<FloatArray> = Channel<FloatArray>(Channel.UNLIMITED).also { channels.addLast(it) }

        fun frames(): Flow<FloatArray> = flow {
            openCount++
            nextError?.let { throw it }
            val ch = if (channels.isNotEmpty()) channels.removeFirst() else Channel(Channel.UNLIMITED)
            latestChannel = ch
            for (frame in ch) emit(frame)
        }

        fun emitSpeechAndSilence(
            ch: Channel<FloatArray> = latestChannel!!,
            speechFrames: Int = 4,
            silenceFrames: Int = 24,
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
    ) : TtsEngine {
        override val sampleRate = 24000
        val spoken = CopyOnWriteArrayList<String>()

        override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
            spoken += text
            gate?.await()
            if (delayPerChunkMs > 0) kotlinx.coroutines.delay(delayPerChunkMs)
            if (!onChunk(FloatArray(240) { 0.1f })) return
        }
    }

    private class FakeFallback : VoiceFallback {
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

        override fun speak(text: String, onDone: () -> Unit) {
            spoken += text
            _state.value = _state.value.copy(speaking = true)
            _state.value = _state.value.copy(speaking = false)
            onDone()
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
            VoiceModelId.ASR_WHISPER_BASE to ModelState.Ready(File(tempDir, "whisper-base").apply { mkdirs() }),
            VoiceModelId.TTS_KOKORO_EN to ModelState.Ready(File(tempDir, "kokoro").apply { mkdirs() }),
        ),
    )

    private fun TestScope.controller(
        models: FakeModelStore = readyAllModels(),
        host: FakeChatHost = FakeChatHost(),
        mic: FakeMic = FakeMic(),
        sttFactory: (File) -> SpeechToText = {
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("hello", "en")
            }
        },
        tts: TtsEngine = FakeTtsEngine(),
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
        kokoroFactory = { tts },
        systemTtsFactory = { tts },
        audioSinkFactory = { sink },
        micFrames = { mic.frames() },
        fallback = fallback,
        hasMicPermission = hasPerm,
        requestMicPermission = onRequestPerm,
        uptimeMs = uptimeMs,
        synthDispatcher = dispatcher,
        audioDispatcher = dispatcher,
        clockMs = { testScheduler.currentTime },
    )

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
        val vc = controller(host = host, mic = mic, sttFactory = { stt })
        val ch = mic.queueChannel()
        vc.tapMic()
        runCurrent()

        // 3 speech frames -> SpeechStart & partial decode #1, then 22 silence frames -> SpeechEnding + SpeechEnd.
        // Because nothing new was spoken after the partial, finish() must reuse it without a 2nd decode.
        mic.emitSpeechAndSilence(ch, speechFrames = 3, silenceFrames = 22)
        runCurrent()

        assertEquals(listOf("yes"), host.submitted)
        assertEquals(1, decodeCalls)
    }

    @Test
    fun whisperSttCreatedLazilyAndRecreatedOnModelChangeOrUnusable() = runTest(dispatcher) {
        val models = readyAllModels()
        val host = FakeChatHost()
        val mic = FakeMic()
        val createdDirs = mutableListOf<File>()
        val decodersReleased = mutableListOf<String>()
        var failNextCreate = false
        val sttFactory: (File) -> SpeechToText = { dir ->
            createdDirs += dir
            WhisperStt(dir, 1, dispatcher) { _, _ ->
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

        // First mic use creates WhisperStt lazily
        val ch1 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch1); runCurrent()
        assertEquals(listOf("whisper-base"), createdDirs.map { it.name })

        // Download whisper-small -> old WhisperStt released, next mic use creates from whisper-small
        val smallDir = File(tempDir, "whisper-small").apply { mkdirs() }
        models.set(VoiceModelId.ASR_WHISPER_SMALL, ModelState.Ready(smallDir))
        runCurrent()
        assertEquals(listOf("whisper-base"), decodersReleased)

        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        assertEquals(listOf("whisper-base", "whisper-small"), createdDirs.map { it.name })

        // Delete whisper-small -> released; fallback to base if base ready
        models.set(VoiceModelId.ASR_WHISPER_SMALL, ModelState.Missing)
        runCurrent()
        assertEquals(listOf("whisper-base", "whisper-small"), decodersReleased)

        // If WhisperStt hits SttModelException (!isUsable), it is dropped and recreated on next use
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

    @Test
    fun vadSpeechDuringSpeakingTriggersBargeIn() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val gate = CompletableDeferred<Unit>()
        val tts = FakeTtsEngine(gate = gate)
        val sink = FakeSink()
        val vc = controller(host = host, mic = mic, tts = tts, sink = sink)

        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(); runCurrent()
        host.sendReply(1L, "Long reply.")
        runCurrent()
        assertEquals(VoicePhase.Speaking, vc.phase.value)

        // Emit VAD speech frames during Speaking -> triggers barge-in
        val speakingMic = mic.latestChannel!!
        repeat(4) { speakingMic.trySend(FloatArray(512) { 0.6f }) }
        runCurrent()
        assertTrue(sink.stopped)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        gate.complete(Unit)
        runCurrent()
    }

    @Test
    fun spokenYesApprovesVoiceConfirmableCardAfter600msGuard() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        var replyText = "haan karo"
        val vc = controller(host = host, mic = mic, sttFactory = {
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(replyText, "hi")
            }
        })

        // Guard not elapsed (< 600ms): must NOT approve
        host.visibleCard = VisibleVoiceCard.Confirm(turnId = 7L, cardId = "c1", shownAtMs = 0L, voiceConfirmable = true)
        val chTooSoon = mic.queueChannel()
        vc.tapMic(); runCurrent()
        advanceTimeBy(100)
        mic.emitSpeechAndSilence(chTooSoon, speechFrames = 3, silenceFrames = 22)
        runCurrent()
        assertTrue(host.confirmed.isEmpty())

        // After 600ms guard: "haan karo" approves that card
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
        val vc = controller(host = host, mic = mic, sttFactory = {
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
        transcript = "nahin"
        val ch2 = mic.queueChannel()
        vc.tapMic(); runCurrent()
        mic.emitSpeechAndSilence(ch2); runCurrent()
        assertEquals(listOf(5L to "c5"), host.cancelled)
    }

    @Test
    fun spokenYesWithRiskyPermissionIsNotApprovedAndSpeaksTapMessage() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val tts = FakeTtsEngine()
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = {
            object : SpeechToText {
                override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("yes", "en")
            }
        })

        advanceTimeBy(1000)
        host.visibleCard = VisibleVoiceCard.Permission(turnId = 9L, cardId = "p1", shownAtMs = 0L, risky = true)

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
        val vc = controller(host = host, mic = mic, tts = tts, sttFactory = {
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
        val vc = controller(host = host, mic = mic, sttFactory = {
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
        repeat(24) { ch.trySend(FloatArray(512) { 0f }) }
        runCurrent()

        assertTrue(host.confirmed.isEmpty())
        assertTrue(host.submitted.isEmpty())
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun emptyTranscriptShowsDidntCatchThatAndReturnsIdle() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = {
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
    fun typedTurnIsSilentUnlessAlwaysSpeakIsOn() = runTest(dispatcher) {
        val host = FakeChatHost(LauncherSettings(voiceReply = true, voiceAlwaysSpeak = false))
        val tts = FakeTtsEngine()
        controller(host = host, tts = tts)

        host.submitTyped("hi", flowOf("Silent reply."))
        runCurrent()
        assertTrue(tts.spoken.isEmpty())

        host.settingsState.value = LauncherSettings(voiceReply = true, voiceAlwaysSpeak = true)
        host.submitTyped("hi 2", flowOf("Spoken reply."))
        runCurrent()
        assertEquals(listOf("Spoken reply."), tts.spoken)
    }

    @Test
    fun holdStartAndHoldEndTranscribesPushToTalk() = runTest(dispatcher) {
        val host = FakeChatHost()
        val mic = FakeMic()
        val vc = controller(host = host, mic = mic, sttFactory = {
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
}
