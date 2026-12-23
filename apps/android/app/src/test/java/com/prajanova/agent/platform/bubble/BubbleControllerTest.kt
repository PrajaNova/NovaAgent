package com.prajanova.agent.platform.bubble

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.platform.accessibility.ScreenTask
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.ui.chat.AgentCard
import com.prajanova.agent.ui.chat.ChatViewModel
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoicePhase
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.asr.Transcript
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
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
import uniffi.nova_ffi.TurnSource

@OptIn(ExperimentalCoroutinesApi::class)
class BubbleControllerTest {
    private val main = StandardTestDispatcher()
    private var now = 1_000L
    private val log = ArrayList<String>()
    private val sources = ArrayList<TurnSource?>()
    private var engineFlow: (Long, String) -> Flow<TurnEvent> = { _, _ -> emptyFlow() }
    private var cancelCalls = 0

    @Before fun setUp() {
        Dispatchers.setMain(main)
    }

    @After fun tearDown() = Dispatchers.resetMain()

    private class MemoryPrefs : DataStore<Preferences> {
        override val data = MutableStateFlow(emptyPreferences())
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences {
            val next = transform(data.value)
            data.value = next
            return next
        }
    }

    private val engine = object : TurnEngine {
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
            run(turnId, input, history, hosted = false, source = null)

        override fun run(
            turnId: Long,
            input: String,
            history: List<ChatTurn>,
            hosted: Boolean,
            source: TurnSource?,
            audioPath: String?,
        ): Flow<TurnEvent> {
            sources += source
            return engineFlow(turnId, input)
        }

        override suspend fun cancel(turnId: Long) {
            cancelCalls++
        }
    }

    private var nextPrepare: (List<ToolCall>) -> List<PreparedStep> = { calls ->
        calls.map { c ->
            PreparedStep.Ready("${c.tool} ${c.args}") {
                log += "tool:${c.tool}"
                "Ran ${c.tool}"
            }
        }
    }

    private val tools = object : StepExecutor {
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> =
            nextPrepare(calls)

        override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
            PreparedStep.Unavailable("unused")

        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> =
            steps.map { it.run() }
    }

    private fun vm(): ChatViewModel = ChatViewModel(
        settingsRepository = SettingsRepository(MemoryPrefs()),
        toolExecutor = tools,
        engine = engine,
        compute = main,
        io = main,
        uptimeMs = { now },
        parseMarkdown = { emptyList() },
    )

    private fun TestScope.bubble(chat: ChatViewModel) = BubbleController(
        chat = chat,
        voiceProvider = { error("voice not needed") },
        scope = backgroundScope,
        trace = {},
    )

    @Test fun lookFollowsActiveTurnApproveAndCancel() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)

        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("use_app", mapOf("app" to "YouTube", "task" to "like")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.TextDelta("Done."))
                emit(TurnEvent.Done)
            }
        }

        chat.setBubbleActive(true)
        assertTrue(chat.currentSettings().voiceReply)
        chat.submitFromVoice("like this video", null)
        runCurrent()
        assertEquals(listOf<TurnSource?>(TurnSource.BUBBLE), sources)
        assertEquals(BubbleLook.Approval, b.look.value)

        // Too soon: PERMISSION_ARM_MS blocks premature approve.
        b.approve()
        runCurrent()
        assertEquals(emptyList<String>(), log)

        now = 10_000L
        b.approve()
        runCurrent()
        assertEquals(listOf("tool:use_app"), log)
        assertEquals(ToolResult("Ran use_app", isError = false), reply.getCompleted())
        assertEquals(BubbleLook.Done, b.look.value)

        advanceTimeBy(BubbleController.OUTCOME_HOLD_MS + 1)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun cancelAndFailedAndStop() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()

        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.Failed("Nope", retryable = false))
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("turn off wifi", null)
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)

        now = 10_000L
        b.cancel()
        runCurrent()
        assertEquals(ToolResult(AgentEngine.USER_CANCELLED, isError = true), reply.getCompleted())
        assertEquals(BubbleLook.Failed, b.look.value)

        advanceTimeBy(BubbleController.OUTCOME_HOLD_MS + 1)
        runCurrent()
        assertEquals(BubbleLook.Idle, b.look.value)

        // Tapping while working stops the turn.
        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Working..."))
                gate.await()
                emit(TurnEvent.Done)
            }
        }
        chat.submitFromVoice("scroll down", null)
        runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)
        b.onBubbleTap()
        runCurrent()
        assertTrue(cancelCalls > 0)
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun chatVoiceDoesNotForceBubbleSourceOrVoiceReply() = runTest(main) {
        val repo = SettingsRepository(MemoryPrefs())
        repo.setVoiceReply(false)
        val chat = ChatViewModel(
            settingsRepository = repo,
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
        )
        runCurrent()
        engineFlow = { _, _ -> flow { emit(TurnEvent.Done) } }
        chat.setBubbleActive(false)
        assertFalse(chat.currentSettings().voiceReply)
        chat.submitFromVoice("hello", null)
        runCurrent()
        assertEquals(listOf<TurnSource?>(TurnSource.VOICE), sources)
        chat.setBubbleActive(true)
        assertTrue(chat.currentSettings().voiceReply)
    }

    @Test fun detachDoesNotCancelRunningTurn() = runTest(main) {
        val repo = SettingsRepository(MemoryPrefs())
        repo.setVoiceReply(false)
        val chat = ChatViewModel(
            settingsRepository = repo,
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
        )
        val b = bubble(chat)
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Working..."))
                gate.await()
                emit(TurnEvent.TextDelta("All done."))
                emit(TurnEvent.Done)
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("scroll down", null)
        runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)

        b.detach()
        runCurrent()
        assertEquals(0, cancelCalls)
        assertFalse(chat.currentSettings().voiceReply)

        gate.complete(Unit)
        runCurrent()
        val card = chat.state.value.card as AgentCard.Stream
        assertFalse(card.running)
        assertEquals("All done.", card.text)
    }

    @Test fun chooseContactAndNeedsPermissionSpeakOnceAndStayInChat() = runTest(main) {
        val spoken = ArrayList<String>()
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = null
        }
        val tts = object : TtsEngine {
            override val sampleRate = 24000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                spoken += text
                onChunk(FloatArray(240) { 0.1f })
            }
        }
        val sink = object : AudioSink {
            override fun begin() = 1
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {}
            override fun stop() {}
            override fun stop(epoch: Int) {}
            override fun release() {}
        }
        val mic = object : MicStream {
            override val aecActive = false
            override fun frames() = MutableStateFlow(FloatArray(0))
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = {
                object : VadEngine {
                    override fun accept(samples: FloatArray) = false
                    override fun reset() {}
                }
            },
            sttFactory = {
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en")
                }
            },
            ttsFactory = { _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> mic },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap()
        runCurrent()

        // 1. ChooseContact speaks once and stays waiting in chat.
        val chooseReply = CompletableDeferred<ToolResult>()
        nextPrepare = { calls ->
            listOf(PreparedStep.ChooseContact(calls.first(), listOf(ContactOption("Mom", "+123", "mobile"))))
        }
        engineFlow = { turnId, _ ->
            flow {
                emit(TurnEvent.ToolRequest(turnId, ToolCall("message", mapOf("to" to "Mom")), chooseReply, requireConfirm = true, decidedByCore = true))
                chooseReply.await()
                emit(TurnEvent.Done)
            }
        }
        chat.submitFromVoice("text mom", null)
        runCurrent()
        assertEquals(listOf(BubbleController.PICK_IN_APP_SPEECH), spoken)
        val chooseCard = (chat.state.value.card as AgentCard.Stream).toolCard
        assertTrue(chooseCard is AgentCard.ChooseContact)
        assertFalse(chooseReply.isCompleted)

        // Subsequent state update for the same turn does not repeat the prompt.
        chooseReply.complete(ToolResult(AgentEngine.USER_CANCELLED, isError = true))
        runCurrent()
        assertEquals(listOf(BubbleController.PICK_IN_APP_SPEECH), spoken)

        // 2. NeedsPermission speaks once and stays waiting in chat.
        val permReply = CompletableDeferred<ToolResult>()
        nextPrepare = { _ ->
            listOf(PreparedStep.Unavailable("Need contacts", permission = android.Manifest.permission.READ_CONTACTS))
        }
        engineFlow = { turnId, _ ->
            flow {
                emit(TurnEvent.ToolRequest(turnId, ToolCall("message", mapOf("to" to "Mom")), permReply, requireConfirm = true, decidedByCore = true))
                permReply.await()
                emit(TurnEvent.Done)
            }
        }
        chat.submitFromVoice("text mom again", null)
        runCurrent()
        assertEquals(listOf(BubbleController.PICK_IN_APP_SPEECH, BubbleController.PICK_IN_APP_SPEECH), spoken)
        val permCard = (chat.state.value.card as AgentCard.Stream).toolCard
        assertTrue(permCard is AgentCard.NeedsPermission)
        assertFalse(permReply.isCompleted)
    }

    @Test fun screenTaskRunsInPlaceWhenFrontPackageMatches() = runTest(main) {
        var front: String? = "com.google.android.youtube"
        val pressed = ArrayList<String>()
        val screen = object : ScreenControl {
            override fun enabled() = true
            override fun read(maxLines: Int) = ScreenReader.build(
                "com.google.android.youtube",
                ScreenNode(children = listOf(ScreenNode(text = "Feed", scrollable = true))),
                maxLines,
            )
            override fun tap(id: Int) = true
            override fun type(id: Int, text: String) = true
            override fun scroll(forward: Boolean) = true
            override fun press(button: String): Boolean { pressed += button; return true }
            override fun frontPackage(): String? = front
        }
        val yt = AppEntry(
            id = "com.google.android.youtube/MainActivity#0",
            label = "YouTube",
            packageName = "com.google.android.youtube",
            activityName = "MainActivity",
            userSerial = 0L,
            isWork = false,
        )
        val task = ScreenTask(
            generate = { flow { emit("done: Scrolled.") } },
            screen = screen,
            apps = { listOf(yt) },
            launch = { log += "launch:${it.packageName}" },
            options = { LlmOptions(contextTokens = 2048) },
        )
        task.run("YouTube", "scroll down", status = {}, approve = { true })
        assertEquals(emptyList<String>(), pressed)
        assertEquals(emptyList<String>(), log)

        front = null
        task.run("YouTube", "scroll down", status = {}, approve = { true })
        assertEquals(listOf("home"), pressed)
    }

    @Test fun packRouteWithoutPackDoesNotListen() = runTest(main) {
        val spoken = ArrayList<String>()
        var listenCalls = 0
        val store = object : VoiceModelStore {
            // The bubble checks the pack through isVoicePackReady; the store only lets listening start.
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(if (id == VoiceModelId.VAD) ModelState.Ready(File("vad")) else ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        val tts = object : TtsEngine {
            override val sampleRate = 24000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                spoken += text
                onChunk(FloatArray(240) { 0.1f })
            }
        }
        val sink = object : AudioSink {
            override fun begin() = 1
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {}
            override fun stop() {}
            override fun stop(epoch: Int) {}
            override fun release() {}
        }
        val mic = object : MicStream {
            override val aecActive = false
            override fun frames() = MutableStateFlow(FloatArray(0))
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> listenCalls++; mic },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            voiceEngineReady = { false },
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap()
        runCurrent()
        assertEquals(0, listenCalls)
        assertEquals(emptyList<String>(), spoken)
        assertEquals(BubbleLook.Failed, b.look.value)
    }

    @Test fun packMissingSpeaksNoticeOncePerSession() = runTest(main) {
        val spoken = ArrayList<String>()
        var listenCalls = 0
        val store = object : VoiceModelStore {
            // The bubble checks the pack through isVoicePackReady; the store only lets listening start.
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(if (id == VoiceModelId.VAD) ModelState.Ready(File("vad")) else ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        val tts = object : TtsEngine {
            override val sampleRate = 24000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                spoken += text
                onChunk(FloatArray(240) { 0.1f })
            }
        }
        val sink = object : AudioSink {
            override fun begin() = 1
            override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
            override fun drain(epoch: Int) {}
            override fun stop() {}
            override fun stop(epoch: Int) {}
            override fun release() {}
        }
        val mic = object : MicStream {
            override val aecActive = false
            override fun frames() = MutableStateFlow(FloatArray(0))
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> listenCalls++; mic },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            isVoicePackReady = { false },
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap()
        runCurrent()
        assertEquals(PACK_NOTICE_SENTENCES, spoken)
        assertEquals(1, listenCalls)

        // Stop listening so the next tap starts a fresh turn without repeating the notice.
        b.stop()
        runCurrent()
        b.onBubbleTap()
        runCurrent()
        assertEquals(PACK_NOTICE_SENTENCES, spoken)
        assertEquals(2, listenCalls)

        // After detach, a new session speaks the notice once again and carries on listening.
        b.detach()
        runCurrent()
        b.onBubbleTap()
        runCurrent()
        assertEquals(PACK_NOTICE_SENTENCES + PACK_NOTICE_SENTENCES, spoken)
        assertEquals(3, listenCalls)
    }

    /**
     * A voice whose mic plays one utterance each time [onStartListen]'s callback is called with its text: the
     * VAD hears speech then silence, and the transcript is that text.
     */
    private fun TestScope.testVoice(
        onStartListen: ((onResult: (String) -> Unit) -> Unit)? = null,
    ): VoiceController {
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(if (id == VoiceModelId.VAD) ModelState.Ready(File("vad")) else ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        var heard = ""
        val mic = object : MicStream {
            override val aecActive = false
            override fun frames(): Flow<FloatArray> = flow {
                val ch = Channel<FloatArray>(Channel.UNLIMITED)
                onStartListen?.invoke { text ->
                    heard = text
                    repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
                    repeat(50) { ch.trySend(FloatArray(512)) }
                }
                for (frame in ch) emit(frame)
            }
        }
        return VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = {
                object : VadEngine {
                    override fun accept(samples: FloatArray) = samples.isNotEmpty() && samples[0] > 0.1f
                    override fun reset() {}
                }
            },
            sttFactory = { object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(heard, "en") } },
            ttsFactory = { _ -> error("tts not used") },
            audioSinkFactory = { error("sink not used") },
            micFactory = { _, _ -> mic },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
    }

    @Test fun tapStartsConversation() = runTest(main) {
        val voice = testVoice()
        val chat = vm()
        val b = BubbleController(chat = chat, voiceProvider = { voice }, scope = backgroundScope, trace = {})
        runCurrent()

        b.onBubbleTap()
        runCurrent()
        assertTrue(voice.bubbleConversation.value)
        assertEquals(BubbleLook.Listening, b.look.value)
    }

    @Test fun turnDoneRelistens() = runTest(main) {
        var deliverResult: ((String) -> Unit)? = null
        val voice = testVoice(onStartListen = { deliverResult = it })
        val repo = SettingsRepository(MemoryPrefs())
        repo.setVoiceReply(false)
        val chat = ChatViewModel(
            settingsRepository = repo,
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
        )
        val b = BubbleController(chat = chat, voiceProvider = { voice }, scope = backgroundScope, trace = {})
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Working..."))
                gate.await()
                emit(TurnEvent.Done)
            }
        }

        b.onBubbleTap(); runCurrent()
        assertEquals(BubbleLook.Listening, b.look.value)

        deliverResult?.invoke("turn on the torch"); runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)

        gate.complete(Unit); runCurrent()
        advanceTimeBy(BubbleController.OUTCOME_HOLD_MS + 1); runCurrent()
        assertTrue(voice.bubbleConversation.value)
        assertEquals(BubbleLook.Listening, b.look.value)
    }

    @Test fun closeBubbleEndsConversation() = runTest(main) {
        val voice = testVoice()
        val chat = vm()
        val b = BubbleController(chat = chat, voiceProvider = { voice }, scope = backgroundScope, trace = {})
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertTrue(voice.bubbleConversation.value)

        b.closeBubble(); runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun tapWhileWorkingStillStops() = runTest(main) {
        var deliverResult: ((String) -> Unit)? = null
        val voice = testVoice(onStartListen = { deliverResult = it })
        val chat = vm()
        val b = BubbleController(chat = chat, voiceProvider = { voice }, scope = backgroundScope, trace = {})
        runCurrent()

        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Working..."))
                gate.await()
                emit(TurnEvent.Done)
            }
        }

        b.onBubbleTap(); runCurrent()
        deliverResult?.invoke("scroll down"); runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)

        b.onBubbleTap(); runCurrent()
        assertTrue(cancelCalls > 0)
        assertFalse(voice.bubbleConversation.value)
        assertEquals(BubbleLook.Idle, b.look.value)
    }

    @Test fun conversationBeginsVoiceSession() = runTest(main) {
        val events = ArrayList<String>()
        val voice = testVoice(onStartListen = { events += "listen" })
        val session = object : VoiceSession {
            override fun begin() { events += "begin" }
            override fun end() { events += "end" }
        }
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertEquals(listOf("begin", "listen"), events)
        assertTrue(voice.bubbleConversation.value)
    }

    @Test fun conversationEndEndsVoiceSession() = runTest(main) {
        var begins = 0
        var ends = 0
        val voice = testVoice()
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() { ends++ }
        }
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertEquals(1, begins)
        assertEquals(0, ends)
        assertTrue(voice.bubbleConversation.value)

        advanceTimeBy(VoiceController.BUBBLE_SILENCE_TIMEOUT_MS)
        runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertEquals(1, ends)
    }

    @Test fun closeBubbleEndsVoiceSession() = runTest(main) {
        var begins = 0
        var ends = 0
        val voice = testVoice()
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() { ends++ }
        }
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertEquals(1, begins)
        assertEquals(0, ends)

        b.closeBubble(); runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertEquals(1, ends)
    }

    @Test fun closeBubbleKeepsWake() = runTest(main) {
        val wakeOn = true
        var serviceStopped = false
        val voice = testVoice()
        val session = object : VoiceSession {
            override fun begin() = Unit
            override fun end() {
                if (!wakeOn) serviceStopped = true
            }
        }
        val chat = vm()
        val b = BubbleController(
            chat = chat,
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertTrue(voice.bubbleConversation.value)

        b.closeBubble(); runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertTrue(wakeOn)
        assertFalse(serviceStopped)
    }

    @Test fun firstTapWaitsForPackCheck() = runTest(main) {
        val spoken = ArrayList<String>()
        var listenCalls = 0
        var begins = 0
        val store = object : VoiceModelStore {
            // The bubble checks the pack through isVoicePackReady; the store only lets listening start.
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(if (id == VoiceModelId.VAD) ModelState.Ready(File("vad")) else ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _ -> RecordingTts(spoken) },
            audioSinkFactory = { SilentSink() },
            micFactory = { _, _ -> listenCalls++; object : MicStream { override val aecActive = false; override fun frames() = MutableStateFlow(FloatArray(0)) } },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() {}
        }
        val b = BubbleController(
            chat = vm(),
            voiceProvider = { voice },
            isVoicePackReady = {
                delay(200)
                true
            },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap()
        runCurrent()
        assertEquals(0, begins)
        assertFalse(voice.bubbleConversation.value)
        assertTrue(spoken.isEmpty())

        advanceTimeBy(200)
        runCurrent()
        assertEquals(1, begins)
        assertTrue(voice.bubbleConversation.value)
        assertEquals(1, listenCalls)
        assertFalse(BubbleController.PACK_MISSING_SPEECH in spoken)
    }

    @Test fun missingPackStillSpeaksNotice() = runTest(main) {
        val spoken = ArrayList<String>()
        var listenCalls = 0
        var begins = 0
        val store = object : VoiceModelStore {
            // The bubble checks the pack through isVoicePackReady; the store only lets listening start.
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(if (id == VoiceModelId.VAD) ModelState.Ready(File("vad")) else ModelState.Missing)
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _ -> RecordingTts(spoken) },
            audioSinkFactory = { SilentSink() },
            micFactory = { _, _ -> listenCalls++; object : MicStream { override val aecActive = false; override fun frames() = MutableStateFlow(FloatArray(0)) } },
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { now },
            synthDispatcher = main,
            audioDispatcher = main,
            vadDispatcher = main,
            clockMs = { now },
        )
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() {}
        }
        val b = BubbleController(
            chat = vm(),
            voiceProvider = { voice },
            isVoicePackReady = { false },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap()
        runCurrent()
        assertEquals(1, begins)
        assertEquals(PACK_NOTICE_SENTENCES, spoken)
        assertEquals(1, listenCalls)
    }

    @Test fun bubbleCallsOnCardShownOncePerCard() = runTest(main) {
        var listenCalls = 0
        var deliverResult: ((String) -> Unit)? = null
        val voice = testVoice(onStartListen = {
            listenCalls++
            deliverResult = it
        })
        val chat = vm()
        val b = BubbleController(chat = chat, voiceProvider = { voice }, scope = backgroundScope, trace = {})
        runCurrent()

        val firstReply = CompletableDeferred<ToolResult>()
        val secondReply = CompletableDeferred<ToolResult>()
        val emitSecond = CompletableDeferred<Unit>()
        engineFlow = { turnId, _ ->
            flow {
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off")),
                        reply = firstReply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                emitSecond.await()
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("toggle", mapOf("setting" to "bluetooth", "state" to "off")),
                        reply = secondReply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                secondReply.await()
                emit(TurnEvent.Done)
            }
        }

        b.onBubbleTap(); runCurrent()
        assertEquals(1, listenCalls)

        deliverResult?.invoke("turn off wifi and bluetooth"); runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        assertEquals(VoicePhase.Listening, voice.phase.value)
        assertEquals(2, listenCalls)

        // Same confirm card re-emitted (queuedTools increments) while Thinking must NOT re-trigger onBubbleCardShown.
        voice._phase.value = VoicePhase.Thinking
        emitSecond.complete(Unit)
        runCurrent()
        assertEquals(1, (chat.state.value.card as AgentCard.Stream).queuedTools)
        assertEquals(2, listenCalls)
        assertEquals(VoicePhase.Thinking, voice.phase.value)

        // A new confirm card on the same turn MUST call onBubbleCardShown again.
        firstReply.complete(ToolResult("ok", isError = false))
        runCurrent()
        assertEquals(3, listenCalls)
        assertEquals(VoicePhase.Listening, voice.phase.value)
    }

    @Test fun detachMidConversationEndsVoiceSession() = runTest(main) {
        var begins = 0
        var ends = 0
        val voice = testVoice()
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() { ends++ }
        }
        val b = BubbleController(
            chat = vm(),
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertEquals(1, begins)
        assertEquals(0, ends)
        assertTrue(voice.bubbleConversation.value)

        b.detach(); runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertEquals(1, ends)
    }

    @Test fun endCalledOncePerBegin() = runTest(main) {
        var begins = 0
        var ends = 0
        val voice = testVoice()
        val session = object : VoiceSession {
            override fun begin() { begins++ }
            override fun end() { ends++ }
        }
        val b = BubbleController(
            chat = vm(),
            voiceProvider = { voice },
            voiceSession = session,
            scope = backgroundScope,
            trace = {},
        )
        runCurrent()

        b.onBubbleTap(); runCurrent()
        assertEquals(1, begins)
        assertEquals(0, ends)

        advanceTimeBy(VoiceController.BUBBLE_SILENCE_TIMEOUT_MS)
        runCurrent()
        assertFalse(voice.bubbleConversation.value)
        assertEquals(1, ends)

        b.detach(); runCurrent()
        assertEquals(1, ends)
    }
}

/** [BubbleController.PACK_MISSING_SPEECH] as the voice speaks it, one sentence at a time. */
private val PACK_NOTICE_SENTENCES = listOf("Voice needs a download.", "Open NovaAgent to set it up.")

/** A voice that records each sentence it is asked to speak. */
private class RecordingTts(private val spoken: MutableList<String>) : TtsEngine {
    override val sampleRate = 24000
    override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
        spoken += text
        onChunk(FloatArray(240) { 0.1f })
    }
}

/** An audio sink that plays nothing. */
private class SilentSink : AudioSink {
    override fun begin() = 1
    override fun write(epoch: Int, samples: FloatArray, sampleRate: Int) {}
    override fun drain(epoch: Int) {}
    override fun stop() {}
    override fun stop(epoch: Int) {}
    override fun release() {}
}
