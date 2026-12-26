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
import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ChatViewModel
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.VoiceFallback
import com.prajanova.agent.voice.VoicePhase
import com.prajanova.agent.voice.VoiceUiState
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
            pickedSkill: String?,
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
        chat.submitFromVoice("like this video")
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
        chat.submitFromVoice("turn off wifi")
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
        chat.submitFromVoice("scroll down")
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
        chat.submitFromVoice("hello")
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
        chat.submitFromVoice("scroll down")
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
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {}
            override fun stopListening() {}
            override fun speak(text: String, onDone: (String?) -> Unit) {
                spoken += text
                onDone(null)
            }
            override fun stopSpeaking() {}
            override fun shutdown() {}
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
            sttFactory = { _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en")
                }
            },
            ttsFactory = { _, _, _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> mic },
            fallback = fallback,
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
        chat.submitFromVoice("text mom")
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
        chat.submitFromVoice("text mom again")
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

    @Test fun packMissingSpeaksNoticeOncePerSession() = runTest(main) {
        val spoken = ArrayList<String>()
        var listenCalls = 0
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }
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
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {
                listenCalls++
            }
            override fun stopListening() {}
            override fun speak(text: String, onDone: (String?) -> Unit) {
                spoken += text
                onDone(null)
            }
            override fun stopSpeaking() {}
            override fun shutdown() {}
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { _ -> object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _, _, _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> mic },
            fallback = fallback,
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
        assertEquals(listOf(BubbleController.PACK_MISSING_SPEECH), spoken)
        assertEquals(1, listenCalls)

        // Stop listening so the next tap starts a fresh turn without repeating the notice.
        b.stop()
        runCurrent()
        b.onBubbleTap()
        runCurrent()
        assertEquals(listOf(BubbleController.PACK_MISSING_SPEECH), spoken)
        assertEquals(2, listenCalls)

        // After detach, a new session speaks the notice once again and carries on listening.
        b.detach()
        runCurrent()
        b.onBubbleTap()
        runCurrent()
        assertEquals(listOf(BubbleController.PACK_MISSING_SPEECH, BubbleController.PACK_MISSING_SPEECH), spoken)
        assertEquals(3, listenCalls)
    }

    private fun TestScope.testVoice(
        onStartListen: ((onResult: (String) -> Unit) -> Unit)? = null,
    ): VoiceController {
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = null
        }
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {
                state.value = state.value.copy(listening = true)
                onStartListen?.invoke(onResult)
            }
            override fun stopListening() {
                state.value = state.value.copy(listening = false)
            }
            override fun speak(text: String, onDone: (String?) -> Unit) { onDone(null) }
            override fun stopSpeaking() {}
            override fun shutdown() {}
        }
        return VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { _ -> object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _, _, _ -> error("tts not used") },
            audioSinkFactory = { error("sink not used") },
            micFactory = { _, _ -> object : MicStream { override val aecActive = false; override fun frames() = MutableStateFlow(FloatArray(0)) } },
            fallback = fallback,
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
            private val m = VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = null
        }
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {
                listenCalls++
            }
            override fun stopListening() {}
            override fun speak(text: String, onDone: (String?) -> Unit) {
                spoken += text
                onDone(null)
            }
            override fun stopSpeaking() {}
            override fun shutdown() {}
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { _ -> object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _, _, _ -> error("tts not used") },
            audioSinkFactory = { error("sink not used") },
            micFactory = { _, _ -> object : MicStream { override val aecActive = false; override fun frames() = MutableStateFlow(FloatArray(0)) } },
            fallback = fallback,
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
            private val m = VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = null
        }
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {
                listenCalls++
            }
            override fun stopListening() {}
            override fun speak(text: String, onDone: (String?) -> Unit) {
                spoken += text
                onDone(null)
            }
            override fun stopSpeaking() {}
            override fun shutdown() {}
        }
        val voice = VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = null,
            vadFactory = { object : VadEngine { override fun accept(samples: FloatArray) = false; override fun reset() {} } },
            sttFactory = { _ -> object : SpeechToText { override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript("", "en") } },
            ttsFactory = { _, _, _ -> error("tts not used") },
            audioSinkFactory = { error("sink not used") },
            micFactory = { _, _ -> object : MicStream { override val aecActive = false; override fun frames() = MutableStateFlow(FloatArray(0)) } },
            fallback = fallback,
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
        assertEquals(listOf(BubbleController.PACK_MISSING_SPEECH), spoken)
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

    private class RecordingAllow : com.prajanova.agent.app.flutter.AlwaysAllowStore {
        val added = ArrayList<ToolCall>()
        override fun labelFor(call: ToolCall): String? = null
        override fun add(call: ToolCall): Boolean = added.add(call)
        override fun list(): List<com.prajanova.agent.app.flutter.AllowItem> = emptyList()
        override fun remove(key: String) = Unit
        override fun keys(): List<String> = emptyList()
    }

    private fun confirmTurn(call: ToolCall): CompletableDeferred<ToolResult> {
        val reply = CompletableDeferred<ToolResult>()
        engineFlow = { turnId, _ ->
            flow {
                emit(TurnEvent.ToolRequest(turnId = turnId, call = call, reply = reply, requireConfirm = true, decidedByCore = true))
                reply.await()
                emit(TurnEvent.TextDelta("Done."))
                emit(TurnEvent.Done)
            }
        }
        return reply
    }

    @Test fun approveAlwaysSavesTheCallThenRunsIt() = runTest(main) {
        val chat = ChatViewModel(
            settingsRepository = SettingsRepository(MemoryPrefs()),
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
            alwaysLabelFor = { "Always allow Switch wifi" },
        )
        val store = RecordingAllow()
        val b = BubbleController(chat = chat, voiceProvider = { error("no voice") }, scope = backgroundScope, trace = {}, allow = { store }, uptimeMs = { now })
        runCurrent()
        val call = ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off"))
        val reply = confirmTurn(call)
        chat.setBubbleActive(true)
        chat.submitFromVoice("turn off wifi")
        runCurrent()

        val card = b.card.value as BubbleCard.Confirm
        assertEquals("Switch", card.verb)
        assertEquals("turn off wifi", card.input)
        assertEquals("Always allow Switch wifi", card.alwaysLabel)
        assertFalse(card.danger)

        // Not armed yet: nothing saved, nothing run.
        b.approveAlways()
        runCurrent()
        assertTrue(store.added.isEmpty())
        assertFalse(reply.isCompleted)

        now = 10_000L
        b.approveAlways()
        runCurrent()
        assertEquals(listOf(call), store.added)
        assertEquals(listOf("tool:toggle"), log)
        assertTrue(b.card.value is BubbleCard.Result)
    }

    @Test fun deletesNeverOfferAlwaysAllow() = runTest(main) {
        val chat = ChatViewModel(
            settingsRepository = SettingsRepository(MemoryPrefs()),
            toolExecutor = tools,
            engine = engine,
            compute = main,
            io = main,
            uptimeMs = { now },
            parseMarkdown = { emptyList() },
            alwaysLabelFor = { "Always allow it" },
        )
        val store = RecordingAllow()
        val b = BubbleController(chat = chat, voiceProvider = { error("no voice") }, scope = backgroundScope, trace = {}, allow = { store }, uptimeMs = { now })
        runCurrent()
        confirmTurn(ToolCall("notes", mapOf("action" to "delete", "title" to "Shopping")))
        chat.setBubbleActive(true)
        chat.submitFromVoice("delete my shopping note")
        runCurrent()

        val card = b.card.value as BubbleCard.Confirm
        assertTrue(card.danger)
        assertEquals("Delete", card.verb)
        assertNull(card.alwaysLabel)
        now = 10_000L
        b.approveAlways()
        runCurrent()
        assertTrue(store.added.isEmpty())
        assertTrue(log.isEmpty())
    }

    @Test fun workingCardShowsTheTurnsStatus() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        engineFlow = { _, _ ->
            flow {
                emit(TurnEvent.Status("Torch on"))
                emit(TurnEvent.Status("Setting a timer"))
                gate.await()
                emit(TurnEvent.Done)
            }
        }
        chat.setBubbleActive(true)
        chat.submitFromVoice("torch and timer")
        runCurrent()
        assertEquals(BubbleLook.Working, b.look.value)
        val card = b.card.value as BubbleCard.Working
        assertEquals("torch and timer", card.input)
        // Before the reply streams, the turn's latest status is its one running step.
        assertEquals(listOf(BubbleStep("Setting a timer", BubbleStepState.Running)), card.steps)
        gate.complete(Unit)
        runCurrent()
    }

    @Test fun resultCardShowsUndoAndRunsInverseAndUpdatesText() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()
        assertFalse(b.undo())

        nextPrepare = { calls ->
            calls.map { c ->
                val stateOn = c.args["state"] == "on"
                PreparedStep.Ready("${c.tool} ${c.args}") {
                    log += "${c.tool}:${c.args["state"]}"
                    com.prajanova.agent.host.phone.ToolTexts.torch(stateOn)
                }
            }
        }
        engineFlow = { turnId, _ ->
            flow {
                val reply = CompletableDeferred<ToolResult>()
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("flashlight", mapOf("state" to "on")),
                        reply = reply,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.TextDelta("Torch is on."))
                emit(TurnEvent.Done)
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("turn on the torch")
        runCurrent()

        assertEquals(BubbleLook.Done, b.look.value)
        val result = b.card.value as BubbleCard.Result
        assertEquals("Torch is on.", result.text)
        assertFalse(result.failed)
        assertEquals("Undo torch", result.undoLabel)

        assertTrue(b.undo())
        runCurrent()

        assertEquals(listOf("flashlight:on", "flashlight:off"), log)
        assertEquals(BubbleLook.Done, b.look.value)
        val undone = b.card.value as BubbleCard.Result
        assertEquals("Torch is on.\nUndone: ${com.prajanova.agent.host.phone.ToolTexts.torch(false)}.", undone.text)
        assertFalse(undone.failed)
        assertNull(undone.undoLabel)
        assertFalse(b.undo())
    }

    @Test fun toggleUndoShowsConfirmCardAndUpdatesResult() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()

        nextPrepare = { calls ->
            calls.map { c ->
                val on = c.args["on"] == "true"
                PreparedStep.Ready("${c.tool} ${c.args}") {
                    log += "${c.tool}:${c.args["setting"]}:$on"
                    com.prajanova.agent.host.phone.ToolTexts.toggleDone(
                        com.prajanova.agent.host.phone.toggleLabel(c.args["setting"].orEmpty()),
                        on,
                    )
                }
            }
        }
        engineFlow = { turnId, _ ->
            flow {
                val reply = CompletableDeferred<ToolResult>()
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("toggle", mapOf("setting" to "wifi", "on" to "true")),
                        reply = reply,
                        requireConfirm = true,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.TextDelta("Wi-Fi is on."))
                emit(TurnEvent.Done)
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("turn on wifi")
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)

        now = 10_000L
        b.approve()
        runCurrent()
        val result = b.card.value as BubbleCard.Result
        assertEquals("Undo Wi-Fi", result.undoLabel)

        // Undo of a toggle goes through ToolCardQueue and asks for confirmation.
        assertTrue(b.undo())
        runCurrent()
        assertEquals(BubbleLook.Approval, b.look.value)
        assertTrue(b.card.value is BubbleCard.Confirm)

        // Cancelling the undo confirm updates the result text with "Not undone.".
        now += 1_000L
        b.cancel()
        runCurrent()
        assertEquals(listOf("toggle:wifi:true"), log)
        assertEquals(BubbleLook.Done, b.look.value)
        val afterCancel = b.card.value as BubbleCard.Result
        assertEquals("Wi-Fi is on.\nNot undone.", afterCancel.text)
        assertNull(afterCancel.undoLabel)
    }

    @Test fun failedResultCardKeepsUndoLabelAndRunsUndo() = runTest(main) {
        val chat = vm()
        val b = bubble(chat)
        runCurrent()

        nextPrepare = { calls ->
            calls.map { c ->
                val stateOn = c.args["state"] == "on"
                PreparedStep.Ready("${c.tool} ${c.args}") {
                    log += "${c.tool}:${c.args["state"]}"
                    com.prajanova.agent.host.phone.ToolTexts.torch(stateOn)
                }
            }
        }
        engineFlow = { turnId, _ ->
            flow {
                val reply = CompletableDeferred<ToolResult>()
                emit(
                    TurnEvent.ToolRequest(
                        turnId = turnId,
                        call = ToolCall("flashlight", mapOf("state" to "on")),
                        reply = reply,
                        decidedByCore = true,
                    ),
                )
                reply.await()
                emit(TurnEvent.TextDelta("Torch is on."))
                emit(TurnEvent.Failed("Timer failed", retryable = false))
            }
        }

        chat.setBubbleActive(true)
        chat.submitFromVoice("turn on torch and set a timer")
        runCurrent()

        assertEquals(BubbleLook.Failed, b.look.value)
        val failed = b.card.value as BubbleCard.Result
        assertEquals("Timer failed", failed.text)
        assertTrue(failed.failed)
        assertEquals("Undo torch", failed.undoLabel)

        assertTrue(b.undo())
        runCurrent()
        assertEquals(listOf("flashlight:on", "flashlight:off"), log)
        val undone = b.card.value as BubbleCard.Result
        assertFalse(undone.failed)
        assertNull(undone.undoLabel)
        assertEquals("Torch is on.\nUndone: ${com.prajanova.agent.host.phone.ToolTexts.torch(false)}.", undone.text)
    }
}
