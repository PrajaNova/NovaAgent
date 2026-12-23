package com.prajanova.agent.ui.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.core.AgentOutcome
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.Source
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.voice.VisibleVoiceCard
import com.prajanova.agent.voice.VoiceChatHost
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.models.VoiceModelStore
import com.prajanova.agent.voice.VoicePhase
import com.prajanova.agent.voice.asr.SpeechToText
import com.prajanova.agent.voice.asr.Transcript
import com.prajanova.agent.voice.audio.MicStream
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.VoiceModelId
import com.prajanova.agent.voice.tts.AudioSink
import com.prajanova.agent.voice.tts.TtsEngine
import com.prajanova.agent.voice.vad.VadEngine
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import com.prajanova.agent.ui.talk.TalkUi

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelVoiceTest {

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeRouter {
        var nextRoute: suspend (String, List<ChatTurn>, (Source) -> Unit) -> AgentOutcome =
            { _, _, _ -> AgentOutcome.Answer("Ok.", Source.LOCAL) }
        suspend fun route(input: String, history: List<ChatTurn>) = nextRoute(input, history) {}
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
        fun script(input: String) = Channel<TurnEvent>(Channel.UNLIMITED).also { scripts[input] = it }
        val audioPaths = mutableListOf<String?>()
        override fun run(
            turnId: Long,
            input: String,
            history: List<ChatTurn>,
            hosted: Boolean,
            source: uniffi.nova_ffi.TurnSource?,
            audioPath: String?,
        ): Flow<TurnEvent> {
            audioPaths += audioPath
            return run(turnId, input, history)
        }
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
            val s = scripts[input]
            if (s != null) {
                for (ev in s) {
                    send(ev)
                    if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                }
            } else {
                val outcome = router.route(input, history)
                when (outcome) {
                    is AgentOutcome.Answer -> {
                        send(TurnEvent.TextDelta(outcome.text))
                        send(TurnEvent.Done)
                    }
                    is AgentOutcome.Failure -> send(TurnEvent.Failed(outcome.message, retryable = true))
                    is AgentOutcome.Actions -> {
                        for (call in outcome.calls) {
                            val reply = CompletableDeferred<ToolResult>()
                            send(TurnEvent.ToolRequest(turnId, call, reply))
                            reply.await()
                        }
                        send(TurnEvent.Done)
                    }
                }
            }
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

    private fun TestScope.vm(): ChatViewModel {
        val vm = ChatViewModel(
            settingsRepository = SettingsRepository(InMemoryPrefs()),
            toolExecutor = executor,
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
            repeat(50) { ch.trySend(FloatArray(512) { 0f }) }
        }
    }

    private fun TestScope.wireVoice(
        vm: ChatViewModel,
        transcript: () -> String,
        spoken: MutableList<String>,
        mic: FakeMic,
    ): VoiceController {
        val store = object : VoiceModelStore {
            private val m = VoiceModelId.entries.associateWith { id ->
                MutableStateFlow<ModelState>(
                    ModelState.Ready(File(tempDir, id.name).apply { mkdirs() }),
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
            sttFactory = {
                object : SpeechToText {
                    override suspend fun transcribe(audio: FloatArray, sampleRate: Int) = Transcript(transcript(), "en")
                }
            },
            ttsFactory = { _ -> tts },
            audioSinkFactory = { sink },
            micFactory = { _, _ -> mic },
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
    fun voiceTurnPassesAudioPath() = runTest(dispatcher) {
        val vm = vm()
        val wav = File(tempDir, "voice-1.wav").apply { writeBytes(ByteArray(44)) }
        val turn = engine.script("set a timer")

        vm.submitFromVoice("set a timer", wav.path); runCurrent()
        assertEquals(listOf<String?>(wav.path), engine.audioPaths)
        assertTrue("the recording is kept while the turn runs", wav.exists())

        turn.send(TurnEvent.TextDelta("Timer set."))
        turn.send(TurnEvent.Done)
        runCurrent()
        assertFalse("the recording is deleted when the turn ends", wav.exists())

        vm.onQueryChange("hi")
        vm.onSubmit(); runCurrent()
        assertEquals(listOf<String?>(wav.path, null), engine.audioPaths)
    }

    @Test
    fun cleanAddEventRunsWithoutConfirmCardFromVoice() = runTest(dispatcher) {
        val vm = vm()
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("add_event", mapOf("title" to "dentist"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Add event: dentist") { "Event added" })
        }
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        wireVoice(vm, { "yes" }, spoken, mic)

        vm.onQueryChange("add event dentist"); runCurrent()
        vm.onSubmit(); runCurrent()

        assertEquals(listOf("Event added"), executor.ran)
        assertTrue(vm.state.value.card !is AgentCard.Confirm)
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

        script.send(TurnEvent.TextDelta("Sentence one. Sentence two. Sentence three. "))
        runCurrent()
        script.send(TurnEvent.TextDelta("Sentence four. Sentence five."))
        script.send(TurnEvent.Done)
        runCurrent()

        // Voice cap is 2 opening sentences plus the on-screen line.
        assertEquals(listOf("Sentence one.", "Sentence two.", VoiceController.MORE_ON_SCREEN), spoken)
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

        vm.submitFromVoice("mid change", null); runCurrent()
        executor.nextPrepare = { calls ->
            val desc = if (calls.single().args["id"] == "1") "Delete note #1" else "Delete note #2"
            listOf(PreparedStep.Ready(desc) { "Deleted $desc" })
        }
        val r1 = CompletableDeferred<ToolResult>()
        val r2 = CompletableDeferred<ToolResult>()
        script.send(TurnEvent.ToolRequest(1L, ToolCall("delete_note", mapOf("id" to "1")), r1))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)

        vc.tapMic(); runCurrent()
        val ch = mic.latest!!
        repeat(4) { ch.trySend(FloatArray(512) { 0.5f }) }
        runCurrent()

        // First card times out and second card appears mid-utterance
        r1.complete(ToolResult("Timed out", isError = true))
        script.send(TurnEvent.ToolRequest(1L, ToolCall("delete_note", mapOf("id" to "2")), r2))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)

        repeat(50) { ch.trySend(FloatArray(512) { 0f }) }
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
            listOf(PreparedStep.Ready("Delete note #1") { "Deleted" })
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
            AgentOutcome.Actions(listOf(ToolCall("delete_note", mapOf("id" to "1"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Delete note #1") { "Deleted" })
        }
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        val cardId = (vm.visibleVoiceCard() as VisibleVoiceCard.Confirm).cardId

        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onResumed(); runCurrent()
        // Immediately after resume, guard is re-stamped so voice cancel is blocked
        assertFalse(vm.cancelFromVoice(1L, cardId))
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard is AgentCard.Confirm)

        advanceTimeBy(PERMISSION_ARM_MS)
        assertTrue(vm.cancelFromVoice(1L, cardId))
        runCurrent()
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard == null)
    }

    @Test
    fun spokenNoCancelsConfirmAndChooseContactIsNeverApproved() = runTest(dispatcher) {
        val vm = vm()
        // 1. ChooseContact never approved by voice "yes"
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("phone_call", mapOf("who" to "Alex"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(
                PreparedStep.ChooseContact(
                    ToolCall("phone_call", mapOf("who" to "Alex")),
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
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard is AgentCard.ChooseContact)
        advanceTimeBy(PERMISSION_ARM_MS + 100)
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard is AgentCard.ChooseContact)

        // 2. Spoken "no" cancels Confirm card (after TTS cooldown + card guard)
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("delete_note", mapOf("id" to "1"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Delete note #1") { "Deleted" })
        }
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 500)
        utterance = "no"
        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard == null)

    }

    @Test
    fun streamToolConfirmRequiresTapWhenCoreAsksAndTypedTurnRespectsAlwaysSpeak() = runTest(dispatcher) {
        val vm = vm()
        val script = engine.script("stream tool")
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "yes" }, spoken, mic)

        // Typed turn is silent when voiceAlwaysSpeak = false
        vm.onQueryChange("stream tool"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(spoken.isEmpty())

        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Run custom safe tool") { "Ran custom #2" })
        }
        val reply = CompletableDeferred<ToolResult>()
        script.send(TurnEvent.ToolRequest(1L, ToolCall("set_alarm", mapOf("id" to "2")), reply, requireConfirm = true, decidedByCore = true))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS + 100)

        vc.tapMic(); runCurrent()
        mic.speak(); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertFalse(reply.isCompleted)
        assertTrue(spoken.any { it.contains("This one needs a tap") })
        spoken.clear()

        vm.onConfirm(1L); runCurrent()
        assertEquals(listOf("Ran custom #2"), executor.ran)
        assertEquals(ToolResult("Ran custom #2", isError = false), reply.await())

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

        vm.submitFromVoice("agent tools", null); runCurrent()

        for (tool in listOf("phone_call", "message", "delete_note")) {
            executor.nextPrepare = {
                listOf(PreparedStep.Ready("Confirm $tool") { "Ran $tool" })
            }
            val reply = CompletableDeferred<ToolResult>()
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
    fun cardAppearing50msBeforeSpeechStartIsNotCancelledOrApproved() = runTest(dispatcher) {
        val vm = vm()
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("delete_note", mapOf("id" to "1"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Delete note #1") { "Deleted" })
        }
        val mic = FakeMic()
        val spoken = mutableListOf<String>()
        val vc = wireVoice(vm, { "no" }, spoken, mic)

        vc.tapMic(); runCurrent()
        val ch = mic.latest!!

        // Card appears, then only 50 ms later SpeechStart fires
        vm.onQueryChange("delete note 1"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard is AgentCard.Confirm)

        advanceTimeBy(50)
        mic.speak(ch); runCurrent()

        assertTrue(executor.ran.isEmpty())
        assertTrue((vm.state.value.card as AgentCard.Stream).toolCard is AgentCard.Confirm)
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

        assertEquals(listOf("One.", "Two.", VoiceController.MORE_ON_SCREEN), spoken)
        assertTrue((vm.state.value.card as AgentCard.Stream).moreOnScreen)
        assertTrue(vc.talkMode.value)
        assertEquals(VoicePhase.Listening, vc.phase.value)
        vc.endTalkMode()
    }

    @Test
    fun talkUiContentShowsSessionTurnsOrActionablePendingCard() {
        val oldAnswer = ThreadItem.AgentItem(
            1L,
            AgentCard.Answer("Old reply", com.prajanova.agent.core.Source.LOCAL, "old"),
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
            AgentCard.Answer("New talk reply", com.prajanova.agent.core.Source.LOCAL, "new"),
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
            AgentCard.ChooseContact(ToolCall("phone_call", emptyMap()), emptyList()),
        )
        val permItem = ThreadItem.AgentItem(4L, AgentCard.NeedsPermission("p", "msg", "in", 1L))
        val answerItem = ThreadItem.AgentItem(
            5L,
            AgentCard.Answer("Hi", Source.LOCAL, "hi"),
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
