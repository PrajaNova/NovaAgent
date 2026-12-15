package dev.draco.launcher.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.PolicyDecision
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.TurnEngine
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.PermissionOption
import dev.draco.launcher.agent.exec.AssistantHandoff
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.StepExecutor
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.FakeAppSource
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.settings.Brain
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.voice.VisibleVoiceCard
import dev.draco.launcher.voice.VoiceChatHost
import dev.draco.launcher.voice.VoiceController
import dev.draco.launcher.voice.VoiceFallback
import dev.draco.launcher.voice.models.VoiceModelStore
import dev.draco.launcher.voice.VoicePhase
import dev.draco.launcher.voice.VoiceUiState
import dev.draco.launcher.voice.asr.SpeechToText
import dev.draco.launcher.voice.asr.Transcript
import dev.draco.launcher.voice.audio.MicStream
import dev.draco.launcher.voice.models.ModelState
import dev.draco.launcher.voice.models.VoiceModelId
import dev.draco.launcher.voice.tts.AudioSink
import dev.draco.launcher.voice.tts.TtsEngine
import dev.draco.launcher.voice.vad.VadEngine
import java.io.File
import java.nio.file.Files
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelVoiceTest {

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeRouter : AgentRouter {
        var nextRoute: suspend (String, List<ChatTurn>, (Source) -> Unit) -> AgentOutcome =
            { _, _, _ -> AgentOutcome.Answer("Ok.", Source.LOCAL, canAskCloud = false) }
        override suspend fun route(input: String, history: List<ChatTurn>, onProgress: (Source) -> Unit) =
            nextRoute(input, history, onProgress)
        override suspend fun askCloud(input: String, history: List<ChatTurn>, onProgress: (Source) -> Unit) =
            AgentOutcome.Failure("stub")
    }

    private class FakeExecutor : StepExecutor {
        var nextPrepare: (List<ToolCall>) -> List<PreparedStep> = { emptyList() }
        val ran = mutableListOf<String>()
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime) = nextPrepare(calls)
        override fun prepareChosen(call: ToolCall, option: ContactOption) = PreparedStep.Unavailable("none")
        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> =
            steps.map { it.run().also { out -> ran += out } }
    }

    private class FakeEngine(private val router: FakeRouter) : TurnEngine {
        val scripts = mutableMapOf<String, Channel<TurnEvent>>()
        val answers = mutableListOf<String?>()
        fun script(input: String) = Channel<TurnEvent>(Channel.UNLIMITED).also { scripts[input] = it }
        override fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
            val s = scripts[input]
            if (s != null) {
                for (ev in s) {
                    send(ev)
                    if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                }
            } else {
                send(TurnEvent.LocalOutcome(router.route(input, history) {}))
                send(TurnEvent.Done)
            }
        }
        override suspend fun answerPermission(turnId: Long, req: AcpEvent.PermissionRequest, optionId: String?, rememberKey: String?) {
            answers += optionId
        }
        override suspend fun cancel(turnId: Long) {}
    }

    private val dispatcher = StandardTestDispatcher()
    private lateinit var tempDir: File
    private lateinit var router: FakeRouter
    private lateinit var executor: FakeExecutor
    private lateinit var engine: FakeEngine

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        tempDir = Files.createTempDirectory("vm-voice-test").toFile()
        router = FakeRouter()
        executor = FakeExecutor()
        engine = FakeEngine(router)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        tempDir.deleteRecursively()
    }

    private fun TestScope.vm(): HomeViewModel {
        val repo = AppRepository(FakeAppSource(emptyList()), backgroundScope, dispatcher).apply { start() }
        val vm = HomeViewModel(
            appRepository = repo,
            settingsRepository = SettingsRepository(InMemoryPrefs()),
            appActions = object : AppActions {
                override fun launch(app: AppEntry) {}
                override fun openInfo(app: AppEntry) {}
                override fun uninstall(app: AppEntry) {}
            },
            launchStats = LaunchStats(InMemoryPrefs()),
            commandRouter = router,
            toolExecutor = executor,
            systemActions = object : AssistantHandoff {
                override fun askGemini() = true
                override fun sendToClaude(text: String) = true
            },
            engine = engine,
            compute = dispatcher,
            io = dispatcher,
            uptimeMs = { testScheduler.currentTime },
        )
        runCurrent()
        return vm
    }

    private class FakeMic : MicStream {
        override var aecActive: Boolean = false
        @Volatile var latest: Channel<FloatArray>? = null
        override fun frames(): Flow<FloatArray> = flow {
            val ch = Channel<FloatArray>(Channel.UNLIMITED)
            latest = ch
            for (f in ch) emit(f)
        }
        fun speak(ch: Channel<FloatArray> = latest!!) {
            repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
            repeat(24) { ch.trySend(FloatArray(512) { 0f }) }
        }
    }

    private fun TestScope.wireVoice(
        vm: HomeViewModel,
        transcript: () -> String,
        spoken: MutableList<String>,
        mic: FakeMic,
    ): VoiceController {
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(
                    if (id == VoiceModelId.ASR_WHISPER_SMALL) ModelState.Missing
                    else ModelState.Ready(File(tempDir, id.name).apply { mkdirs() }),
                )
            }
            override fun state(id: VoiceModelId): StateFlow<ModelState> = m.getValue(id)
            override suspend fun ready(id: VoiceModelId): File? = (m.getValue(id).value as? ModelState.Ready)?.dir
        }
        val tts = object : TtsEngine {
            override val sampleRate = 24000
            override suspend fun synth(text: String, onChunk: (FloatArray) -> Boolean) {
                spoken += text
                if (!onChunk(FloatArray(240) { 0.1f })) return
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
        val fallback = object : VoiceFallback {
            override val state = MutableStateFlow(VoiceUiState())
            override fun startListening(onPartial: (String) -> Unit, onResult: (String) -> Unit, onError: (String) -> Unit) {}
            override fun stopListening() {}
            override fun speak(text: String, onDone: (String?) -> Unit) { onDone(null) }
            override fun stopSpeaking() {}
            override fun shutdown() {}
        }
        return VoiceController(
            models = store,
            scope = backgroundScope,
            initialHost = vm,
            vadFactory = {
                object : VadEngine {
                    override fun accept(samples: FloatArray) = samples.isNotEmpty() && samples[0] > 0.1f
                    override fun reset() {}
                }
            },
            sttFactory = { _, _ ->
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(transcript(), "en")
                }
            },
            kokoroFactory = { _, _, _ -> tts },
            systemTtsFactory = { _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { mic },
            fallback = fallback,
            hasMicPermission = { true },
            requestMicPermission = {},
            uptimeMs = { testScheduler.currentTime },
            synthDispatcher = dispatcher,
            audioDispatcher = dispatcher,
            vadDispatcher = dispatcher,
            clockMs = { testScheduler.currentTime },
        )
    }

    @Test
    fun spokenYesApprovesConfirmCardAfterGuard() = runTest(dispatcher) {
        val vm = vm()
        // Not an always-tap tool (call / message / delete_note / toggle), so a spoken yes may approve it.
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("add_event", mapOf("title" to "dentist"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Add event: dentist", needsConfirm = true) { "Note deleted" })
        }
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        // Show Confirm card
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Confirm)

        // Wait > 600ms guard + onset frames so audioStartMs >= shownAtMs + PERMISSION_ARM_MS
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()

        assertEquals(listOf("Note deleted"), executor.ran)
        assertEquals(AgentCard.Done("Note deleted"), vm.state.value.card)
    }

    @Test
    fun spokenYesOnRiskyPermissionDoesNotApproveAndSpeaksTapNotice() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("risky op")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        vm.submitFromVoice("risky op"); runCurrent()
        val req = AcpEvent.PermissionRequest(
            requestId = JsonPrimitive(1),
            toolCall = AcpEvent.ToolCall("tc1", "phone_shell", "execute", "pending", buildJsonObject { put("command", "rm -rf /tmp/x") }),
            options = listOf(PermissionOption("allow", "Allow", "allow_once"), PermissionOption("deny", "Deny", "reject_once")),
        )
        script.send(TurnEvent.Permission(req, PolicyDecision.AlwaysAsk))
        runCurrent()

        advanceTimeBy(PERMISSION_ARM_MS)
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()

        assertTrue(engine.answers.isEmpty())
        assertTrue(spoken.any { it.contains("This one needs a tap") })
    }

    @Test
    fun streamedTurnSpeaksSentencesAndMarksMoreOnScreen() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("tell me a story")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "tell me a story" }, spoken, mic)

        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        script.send(TurnEvent.TextDelta("Sentence one. Sentence two. "))
        runCurrent()
        script.send(TurnEvent.TextDelta("Sentence three."))
        script.send(TurnEvent.Done)
        runCurrent()

        assertEquals(listOf("Sentence one.", "Sentence two."), spoken)
        assertTrue((vm.state.value.card as AgentCard.Stream).moreOnScreen)
        assertEquals(VoicePhase.Idle, vc.phase.value)
    }

    @Test
    fun cardChangingMidUtteranceApprovesNothingInViewModel() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("mid change")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        vm.submitFromVoice("mid change"); runCurrent()
        executor.nextPrepare = { calls ->
            val desc = if (calls.single().args["id"] == "1") "Delete note #1" else "Delete note #2"
            listOf(PreparedStep.Ready(desc, needsConfirm = true) { "Deleted $desc" })
        }
        val r1 = CompletableDeferred<McpToolResult>()
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(1L, ToolCall("delete_note", mapOf("id" to "1")), r1))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)

        vc.tapMic(); runCurrent()
        val ch = mic.latest!!
        repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
        runCurrent()

        // First card times out and second card appears mid-utterance
        r1.complete(McpToolResult("Timed out", isError = true))
        script.send(TurnEvent.ToolRequest(1L, ToolCall("delete_note", mapOf("id" to "2")), r2))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)

        repeat(24) { ch.trySend(FloatArray(512) { 0f }) }
        runCurrent()

        assertTrue(executor.ran.isEmpty())
        assertFalse(r2.isCompleted)
    }

    @Test
    fun alwaysTapLocalConfirmCardIsNeverApprovedByVoice() = runTest(dispatcher) {
        val vm = vm()
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("delete_note", mapOf("id" to "1"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Delete note #1", needsConfirm = true) { "Deleted" })
        }
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        val card = vm.visibleVoiceCard() as VisibleVoiceCard.Confirm
        assertFalse(card.voiceConfirmable)

        advanceTimeBy(PERMISSION_ARM_MS * 2)
        assertFalse(vm.confirmFromVoice(1L, card.cardId))
        assertTrue(executor.ran.isEmpty())
    }

    @Test
    fun onResumedRestampsStandaloneConfirmGuardAgainstVoice() = runTest(dispatcher) {
        val vm = vm()
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("add_event", mapOf("title" to "dentist"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Add event: dentist", needsConfirm = true) { "Deleted" })
        }
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        val cardId = (vm.visibleVoiceCard() as VisibleVoiceCard.Confirm).cardId

        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onResumed(); runCurrent()
        // Immediately after resume, guard is re-stamped so voice confirm is blocked
        assertFalse(vm.confirmFromVoice(1L, cardId))

        advanceTimeBy(PERMISSION_ARM_MS)
        assertTrue(vm.confirmFromVoice(1L, cardId))
    }

    @Test
    fun spokenNoCancelsConfirmAndDeniesPermissionAndChooseContactIsNeverApproved() = runTest(dispatcher) {
        val vm = vm()
        // 1. ChooseContact never approved by voice "yes"
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("call", mapOf("who" to "Alex"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(
                PreparedStep.ChooseContact(
                    ToolCall("call", mapOf("who" to "Alex")),
                    listOf(ContactOption("Alex", "123", "mobile")),
                ),
            )
        }
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        var utterance = "yes"
        val vc = wireVoice(vm, { utterance }, spoken, mic)

        vm.onQueryChange("call alex"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.ChooseContact)
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue(vm.state.value.card is AgentCard.ChooseContact)

        // 2. Spoken "nahin" cancels Confirm card (after TTS cooldown + card guard)
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("delete_note", mapOf("id" to "1"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Delete note #1", needsConfirm = true) { "Deleted" })
        }
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 500)
        utterance = "nahin"
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue(vm.state.value.card is AgentCard.Status)

        // 3. Spoken "no" denies risky PermissionPrompt
        val script = engine.script("risky deny")
        vm.submitFromVoice("risky deny"); runCurrent()
        val req = AcpEvent.PermissionRequest(
            requestId = JsonPrimitive(2),
            toolCall = AcpEvent.ToolCall("tc2", "phone_shell", "execute", "pending", buildJsonObject { put("command", "rm x") }),
            options = listOf(PermissionOption("allow", "Allow", "allow_once"), PermissionOption("deny", "Deny", "reject_once")),
        )
        script.send(TurnEvent.Permission(req, PolicyDecision.AlwaysAsk)); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        utterance = "no"
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertEquals(listOf("deny"), engine.answers)
    }

    @Test
    fun streamToolConfirmApprovesOnHaanAfterGuardAndTypedTurnRespectsAlwaysSpeak() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("stream tool")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "haan" }, spoken, mic)

        // Typed turn is silent when voiceAlwaysSpeak = false
        vm.onQueryChange("stream tool"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(spoken.isEmpty())

        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Run custom safe tool", needsConfirm = true) { "Ran custom #2" })
        }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(1L, ToolCall("custom_confirm", mapOf("id" to "2")), reply))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 100)

        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertEquals(listOf("Ran custom #2"), executor.ran)
        assertEquals(McpToolResult("Ran custom #2", isError = false), reply.await())

        script.send(TurnEvent.Done); runCurrent()
        assertTrue(spoken.isEmpty())
    }

    @Test
    fun agentConfirmToolsAndCancelPrimaryAreNotVoiceConfirmableAndSpeakTapMessage() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("agent tools")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        vm.submitFromVoice("agent tools"); runCurrent()

        for (tool in listOf("call", "message", "delete_note")) {
            executor.nextPrepare = {
                listOf(PreparedStep.Ready("Confirm $tool", needsConfirm = true) { "Ran $tool" })
            }
            val reply = CompletableDeferred<McpToolResult>()
            script.send(TurnEvent.ToolRequest(1L, ToolCall(tool, emptyMap()), reply))
            runCurrent()

            val confirmCard = (vm.state.value.card as AgentCard.Stream).toolCard as AgentCard.Confirm
            assertTrue("$tool must have cancelPrimary=true", confirmCard.cancelPrimary)
            assertFalse("$tool must have voiceConfirmable=false", confirmCard.voiceConfirmable)

            advanceTimeBy(VoiceController.TTS_CONFIRM_COOLDOWN_MS + 200)
            vc.tapMic(); runCurrent()
            mic.speak(); runCurrent()

            assertTrue("$tool must not execute from voice", executor.ran.isEmpty())
            assertFalse("$tool reply must still be pending", reply.isCompleted)
            assertTrue("Expected tap-required notice for $tool", spoken.any { it.contains("This one needs a tap") })
            spoken.clear()

            // Cancel via tap so next tool can be tested
            vm.onCancelCard(1L); runCurrent()
        }
    }

    @Test
    fun cardAppearing50msBeforeSpeechStartIsNotApproved() = runTest(dispatcher) {
        val vm = vm()
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("custom_confirm", emptyMap())), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Run safe action", needsConfirm = true) { "Ran safe" })
        }
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        vc.tapMic(); runCurrent()
        val ch = mic.latest!!

        // Card appears, then only 50 ms later SpeechStart fires
        vm.onQueryChange("do safe action"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Confirm)

        advanceTimeBy(50)
        mic.speak(ch); runCurrent()

        assertTrue(executor.ran.isEmpty())
        assertTrue(vm.state.value.card is AgentCard.Confirm)
        assertEquals("Tap the card", vc.message.value)
    }

    @Test
    fun talkModeStreamedTurnSpeaksUpTo6SentencesAndMarksMoreOnScreenOn7th() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("tell me more")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "tell me more" }, spoken, mic)

        vc.startTalkMode(); runCurrent()
        mic.speak(); runCurrent()
        assertEquals(VoicePhase.Thinking, vc.phase.value)

        script.send(TurnEvent.TextDelta("One. Two. Three. Four. Five. Six. "))
        runCurrent()
        script.send(TurnEvent.TextDelta("Seven."))
        script.send(TurnEvent.Done)
        runCurrent()

        assertEquals(listOf("One.", "Two.", "Three.", "Four.", "Five.", "Six."), spoken)
        assertTrue((vm.state.value.card as AgentCard.Stream).moreOnScreen)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endTalkMode()
    }

    @Test
    fun talkUiContentShowsSessionTurnsOrActionablePendingCard() {
        val oldAnswer = ThreadItem.AgentItem(
            1L,
            AgentCard.Answer("Old reply", dev.draco.launcher.agent.Source.LOCAL, false, null, "old"),
        )
        val stateWithOldOnly = HomeUiState(
            thread = listOf(ThreadItem.UserMsg(1L, "old"), oldAnswer),
            actionableTurnId = null,
        )
        assertEquals(null, TalkUi.latestItem(stateWithOldOnly, baseTurnId = 1L))

        val pendingConfirm = ThreadItem.AgentItem(
            2L,
            AgentCard.Confirm(listOf("Delete note"), emptyList(), id = 10L),
        )
        val stateWithPending = HomeUiState(
            thread = listOf(ThreadItem.UserMsg(1L, "old"), oldAnswer, pendingConfirm),
            actionableTurnId = 2L,
        )
        assertEquals(pendingConfirm, TalkUi.latestItem(stateWithPending, baseTurnId = 2L))

        val newAnswer = ThreadItem.AgentItem(
            3L,
            AgentCard.Answer("New talk reply", dev.draco.launcher.agent.Source.LOCAL, false, null, "new"),
        )
        val stateWithNew = HomeUiState(
            thread = listOf(oldAnswer, ThreadItem.UserMsg(3L, "new"), newAnswer),
            actionableTurnId = 3L,
        )
        assertEquals(newAnswer, TalkUi.latestItem(stateWithNew, baseTurnId = 1L))
        assertEquals("Listening", TalkUi.phaseLabel(VoicePhase.Listening))
        assertEquals("Thinking", TalkUi.phaseLabel(VoicePhase.Thinking))
        assertEquals("Speaking", TalkUi.phaseLabel(VoicePhase.Speaking))
    }

    @Test
    fun talkUiRestrictsInterruptWhenActionableCardVisible() {
        val confirmItem = ThreadItem.AgentItem(2L, AgentCard.Confirm(listOf("Send"), emptyList(), id = 1L))
        val contactItem = ThreadItem.AgentItem(
            3L,
            AgentCard.ChooseContact(ToolCall("call", emptyMap()), emptyList()),
        )
        val permItem = ThreadItem.AgentItem(4L, AgentCard.NeedsPermission("p", "msg", "in", 1L))
        val answerItem = ThreadItem.AgentItem(
            5L,
            AgentCard.Answer("Hi", Source.LOCAL, false, null, "hi"),
        )

        assertTrue(TalkUi.isActionableCardVisible(HomeUiState(thread = listOf(confirmItem), actionableTurnId = 2L), 1L))
        assertTrue(TalkUi.isActionableCardVisible(HomeUiState(thread = listOf(contactItem), actionableTurnId = 3L), 1L))
        assertTrue(TalkUi.isActionableCardVisible(HomeUiState(thread = listOf(permItem), actionableTurnId = 4L), 1L))
        assertFalse(TalkUi.isActionableCardVisible(HomeUiState(thread = listOf(answerItem), actionableTurnId = 5L), 1L))
        assertFalse(TalkUi.isActionableCardVisible(HomeUiState(thread = listOf(confirmItem), actionableTurnId = null), 1L))
    }

    @Test
    fun dismissTalkHintPersistsSettingOnce() = runTest(dispatcher) {
        val vm = vm()
        assertTrue(vm.state.value.settingsLoaded)
        assertFalse(vm.state.value.settings.talkHintShown)
        vm.dismissTalkHint(); runCurrent()
        assertTrue(vm.state.value.settings.talkHintShown)
    }
}
