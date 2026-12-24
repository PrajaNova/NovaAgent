package com.prajanova.agent.ui.chat

import com.prajanova.agent.voice.VOICE_PACK_NEEDED
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.core.PhoneBrainSettings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prajanova.agent.core.AgentOutcome
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.core.SettingsRepository
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import com.prajanova.agent.platform.apps.AppActions
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppRepository

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelTest {

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeActions : AppActions {
        val launched = mutableListOf<AppEntry>()
        val info = mutableListOf<AppEntry>()
        val uninstalled = mutableListOf<AppEntry>()
        override fun launch(app: AppEntry) { launched += app }
        override fun openInfo(app: AppEntry) { info += app }
        override fun uninstall(app: AppEntry) { uninstalled += app }
    }

    private class StubRouter {
        val routed = mutableListOf<String>()
        fun route(input: String): AgentOutcome {
            routed += input
            return AgentOutcome.Failure("stub")
        }
    }

    /** Every input gets the same failure outcome from [router]. */
    private class StubEngine(private val router: StubRouter) : TurnEngine {
        val runs = mutableListOf<Triple<Long, String, List<ChatTurn>>>()
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
            runs += Triple(turnId, input, history)
            router.route(input)
            emit(TurnEvent.Failed("stub", retryable = false))
        }
        override suspend fun cancel(turnId: Long) = Unit
    }

    private class StubExecutor : StepExecutor {
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> = emptyList()
        override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
            PreparedStep.Unavailable("stub")
        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> = emptyList()
    }

    private val dispatcher = StandardTestDispatcher()
    private lateinit var settings: SettingsRepository
    private lateinit var prefs: InMemoryPrefs
    private lateinit var router: StubRouter

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        prefs = InMemoryPrefs()
        settings = SettingsRepository(prefs)
        router = StubRouter()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private val phoneBrainMissing = MutableStateFlow(false)
    private val activeModel = MutableStateFlow(BuiltInModels.DEFAULT)
    private val speechPackReady = MutableStateFlow(true)
    private val engine by lazy { StubEngine(router) }

    private var defaultModelUses = 0
    private var useDefaultModelImpl: suspend () -> Unit = { defaultModelUses++ }

    private fun TestScope.vm(): ChatViewModel {
        val vm = ChatViewModel(
            settings,
            StubExecutor(),
            engine = engine,
            compute = dispatcher,
            phoneBrainMissing = phoneBrainMissing,
            activeModel = activeModel,
            speechPackReady = speechPackReady,
            useDefaultModel = { useDefaultModelImpl() },
        )
        runCurrent()
        return vm
    }

    @Test fun openComposerSetsComposerOpen() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); runCurrent()
        assertTrue(vm.state.value.composerOpen)
    }

    @Test fun closeComposerKeepsQuery() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spo"); runCurrent()
        vm.closeComposer(); runCurrent()
        assertFalse(vm.state.value.composerOpen)
        assertEquals("spo", vm.state.value.query)
    }

    @Test fun homeSubmitRoutesToAgent() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spoti"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(listOf("spoti"), router.routed)
    }

    @Test fun downloadCardActionOpensThePhoneBrainSettings() = runTest(dispatcher) {
        val vm = vm()
        var opened = 0
        backgroundScope.launch { vm.openPhoneBrainSettings.collect { opened++ } }
        runCurrent()

        vm.onFailureAction(com.prajanova.agent.core.TurnAction.OPEN_PHONE_BRAIN_SETTINGS); runCurrent()
        assertEquals(1, opened)

        vm.onOpenPhoneBrainSettings(); runCurrent()
        assertEquals(2, opened)
    }

    @Test fun failedSwitchToQwenDoesNotCrash() = runTest(dispatcher) {
        useDefaultModelImpl = { throw java.io.IOException("disk full") }
        val vm = vm()
        vm.onFailureAction(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        vm.onFailureAction(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL); runCurrent()
    }

    @Test fun useDefaultModelButtonSwitchesToQwen() = runTest(dispatcher) {
        val vm = vm()
        vm.onFailureAction(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        assertEquals(1, defaultModelUses)
    }

    @Test fun retryWaitsForModelSwitch() = runTest(dispatcher) {
        var runs = 0
        val engine = object : TurnEngine {
            override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
                runs++
                if (runs == 1) {
                    emit(
                        TurnEvent.Failed(
                            "Not enough free memory for Gemma (needs about 7.5 GB, 3.9 GB free)",
                            retryable = true,
                            action = com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL,
                        ),
                    )
                } else {
                    emit(TurnEvent.TextDelta("Paris"))
                    emit(TurnEvent.Done)
                }
            }
            override suspend fun cancel(turnId: Long) = Unit
        }
        val switchGate = CompletableDeferred<Unit>()
        val vm = ChatViewModel(
            settings,
            StubExecutor(),
            engine = engine,
            compute = dispatcher,
            io = dispatcher,
            useDefaultModel = { switchGate.await() },
        )
        runCurrent()

        vm.openComposer(); vm.onQueryChange("capital of france"); runCurrent()
        vm.onSubmit(); runCurrent()
        val failedItem = vm.state.value.thread.last() as ThreadItem.AgentItem
        val failedCard = failedItem.card as AgentCard.Stream
        assertEquals(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL, failedCard.failed?.action)
        assertEquals(1, runs)

        // Start switch, then tap Retry while switch is still in progress.
        vm.onFailureAction(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        vm.onRetry(failedItem.turnId); runCurrent()
        assertEquals(1, runs)
        assertTrue((vm.state.value.thread.last() as ThreadItem.AgentItem).card is AgentCard.Working)

        // Once switch completes, the retried turn runs.
        switchGate.complete(Unit); runCurrent()
        assertEquals(2, runs)
        val doneCard = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
        assertEquals("Paris", doneCard.text)
        assertNull(doneCard.failed)
    }

    @Test fun switchingModelClearsFailureCardAction() = runTest(dispatcher) {
        val engine = object : TurnEngine {
            override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
                emit(
                    TurnEvent.Failed(
                        "Not enough free memory for Gemma (needs about 7.5 GB, 3.9 GB free)",
                        retryable = true,
                        action = com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL,
                    ),
                )
            }
            override suspend fun cancel(turnId: Long) = Unit
        }
        val switchGate = CompletableDeferred<Unit>()
        val vm = ChatViewModel(
            settings,
            StubExecutor(),
            engine = engine,
            compute = dispatcher,
            io = dispatcher,
            useDefaultModel = { switchGate.await() },
        )
        runCurrent()

        vm.openComposer(); vm.onQueryChange("capital of france"); runCurrent()
        vm.onSubmit(); runCurrent()
        val before = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
        assertEquals(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL, before.failed?.action)

        vm.onFailureAction(com.prajanova.agent.core.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        switchGate.complete(Unit); runCurrent()

        val after = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
        assertNull(after.failed?.action)
        assertTrue(after.failed!!.retryable)
    }

    @Test fun micShownOnPackRouteWithPack() = runTest(dispatcher) {
        activeModel.value = BuiltInModels.QWEN35_2B
        speechPackReady.value = true
        val vm = vm()
        assertTrue(vm.state.value.micVisible)
        assertNull(vm.state.value.voiceNote)
    }

    @Test fun micHiddenOnPackRouteWithoutPack() = runTest(dispatcher) {
        activeModel.value = BuiltInModels.QWEN35_2B
        speechPackReady.value = false
        val vm = vm()
        assertFalse(vm.state.value.micVisible)
        assertEquals(VOICE_PACK_NEEDED, vm.state.value.voiceNote)
        speechPackReady.value = true; runCurrent()
        assertTrue(vm.state.value.micVisible)
    }

    @Test fun micShownWithOmniWithoutPack() = runTest(dispatcher) {
        activeModel.value = BuiltInModels.QWEN35_2B
        speechPackReady.value = false
        val vm = vm()
        activeModel.value = BuiltInModels.LFM3_OMNI_2B; runCurrent()
        assertTrue(vm.state.value.micVisible)
        assertNull(vm.state.value.voiceNote)
    }

    @Test fun voicePackChoiceNeedsThePackEvenWithOmni() = runTest(dispatcher) {
        activeModel.value = BuiltInModels.LFM3_OMNI_2B
        speechPackReady.value = false
        settings.setVoiceEngine(com.prajanova.agent.voice.VoiceEngineChoice.PACK)
        val vm = vm()
        assertFalse(vm.state.value.micVisible)
        assertEquals(VOICE_PACK_NEEDED, vm.state.value.voiceNote)
    }

    @Test fun nudgeShowsWhenTheModelIsMissing() = runTest(dispatcher) {
        phoneBrainMissing.value = true
        val vm = vm()
        assertTrue(vm.state.value.phoneBrainNudge)

        phoneBrainMissing.value = false; runCurrent()
        assertFalse(vm.state.value.phoneBrainNudge)
    }

    @Test fun stateEmitsBeforePhoneBrainMissingWithoutFlashingNudge() = runTest(dispatcher) {
        val gate = CompletableDeferred<Unit>()
        val vm = ChatViewModel(
            settings,
            StubExecutor(),
            engine = StubEngine(router),
            compute = dispatcher,
            phoneBrainMissing = flow {
                gate.await()
                emit(true)
            },
        )
        runCurrent()

        assertTrue(vm.state.value.settingsLoaded)
        assertFalse(vm.state.value.phoneBrainNudge)

        gate.complete(Unit); runCurrent()
        assertTrue(vm.state.value.phoneBrainNudge)
    }

    @Test fun everyTurnRunsOnThePhoneBrain() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("what is the capital of France"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(listOf("what is the capital of France"), engine.runs.map { it.second })
        assertEquals(emptyList<ChatTurn>(), engine.runs.single().third)
    }

    @Test fun replyTaintedPersistsAndReopenedHistoryCarriesTaintFlags() = runTest(dispatcher) {
        val chatsDb = uniffi.nova_ffi.ChatsStore.openInMemory()
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val store = com.prajanova.agent.core.ChatStore(chatsDb, clock = { 1_000L })
            val recordedHistories = mutableListOf<List<ChatTurn>>()
            var nextReply = "Battery is 80%."
            var emitTainted = false
            val fakeEngine = object : TurnEngine {
                override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = flow {
                    recordedHistories += history
                    emit(TurnEvent.TextDelta(nextReply))
                    if (emitTainted) emit(TurnEvent.ReplyTainted)
                    emit(TurnEvent.Done)
                }
                override suspend fun cancel(turnId: Long) = Unit
            }

            suspend fun waitSaved(id: String, count: Int) {
                for (i in 0 until 200) {
                    runCurrent()
                    val saved = kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(id) }
                    if (saved.size >= count) return
                    Thread.sleep(5)
                }
            }

            val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    ChatViewModel(
                        settings, StubExecutor(), engine = fakeEngine,
                        compute = dispatcher, io = dispatcher, chatStore = store,
                    ) as T
            }

            val vm1 = androidx.lifecycle.ViewModelProvider(vmStore, factory)["vm1", ChatViewModel::class.java]
            runCurrent()
            vm1.onQueryChange("battery"); vm1.onSubmit(); runCurrent()
            val cleanChatId = vm1.state.value.chatId!!
            waitSaved(cleanChatId, 2)
            assertFalse(kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(cleanChatId)[1].tainted })

            vm1.closeThread(); runCurrent()
            emitTainted = true
            nextReply = "Your note says hello."
            vm1.onQueryChange("read notes"); vm1.onSubmit(); runCurrent()
            val taintedChatId = vm1.state.value.chatId!!
            waitSaved(taintedChatId, 2)
            assertTrue(kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(taintedChatId)[1].tainted })

            // Reopen both chats in a fresh ViewModel and confirm history carries the saved tainted flags.
            val vm2 = androidx.lifecycle.ViewModelProvider(vmStore, factory)["vm2", ChatViewModel::class.java]
            runCurrent()
            vm2.openChat(cleanChatId)
            for (i in 0 until 200) {
                runCurrent()
                if (vm2.state.value.chatId == cleanChatId) break
                Thread.sleep(5)
            }
            emitTainted = false
            vm2.onQueryChange("turn the torch on please"); vm2.onSubmit(); runCurrent()
            assertEquals(
                listOf(ChatTurn(true, "battery", false, false), ChatTurn(false, "Battery is 80%.", false, false)),
                recordedHistories.last(),
            )
            waitSaved(cleanChatId, 4)

            vm2.openChat(taintedChatId)
            for (i in 0 until 200) {
                runCurrent()
                if (vm2.state.value.chatId == taintedChatId) break
                Thread.sleep(5)
            }
            vm2.onQueryChange("turn the torch on please"); vm2.onSubmit(); runCurrent()
            assertEquals(
                listOf(ChatTurn(true, "read notes", false, false), ChatTurn(false, "Your note says hello.", true, false)),
                recordedHistories.last(),
            )
            waitSaved(taintedChatId, 4)
        } finally {
            vmStore.clear()
            runCurrent()
            chatsDb.close()
        }
    }

    @Test fun stoppedTaintedTurnSavesReplyWithTaintedTrue() = runTest(dispatcher) {
        val chatsDb = uniffi.nova_ffi.ChatsStore.openInMemory()
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val store = com.prajanova.agent.core.ChatStore(chatsDb, clock = { 1_000L })
            val events = kotlinx.coroutines.channels.Channel<TurnEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val recordedHistories = mutableListOf<List<ChatTurn>>()
            val fakeEngine = object : TurnEngine {
                override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
                    kotlinx.coroutines.flow.channelFlow {
                        recordedHistories += history
                        if (input == "read notes") {
                            for (ev in events) {
                                send(ev)
                                if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                            }
                        } else {
                            send(TurnEvent.Done)
                        }
                    }
                override suspend fun cancel(turnId: Long) = Unit
            }

            val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    ChatViewModel(
                        settings, StubExecutor(), engine = fakeEngine,
                        compute = dispatcher, io = dispatcher, chatStore = store,
                    ) as T
            }
            val vm = androidx.lifecycle.ViewModelProvider(vmStore, factory)[ChatViewModel::class.java]
            runCurrent()
            vm.onQueryChange("read notes"); vm.onSubmit(); runCurrent()
            val turnId = (vm.state.value.thread.last() as ThreadItem.AgentItem).turnId
            val chatId = vm.state.value.chatId!!

            events.send(TurnEvent.ReplyTainted)
            events.send(TurnEvent.TextDelta("Your note says "))
            runCurrent()

            vm.onCancelCard(turnId); runCurrent()
            events.close(); runCurrent()

            val stoppedCard = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
            assertFalse(stoppedCard.running)
            assertEquals("Stopped", stoppedCard.status)
            assertTrue(stoppedCard.tainted)

            for (i in 0 until 200) {
                runCurrent()
                val saved = kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }
                if (saved.size >= 2) {
                    assertEquals("Your note says ", saved[1].text)
                    assertTrue(saved[1].tainted)
                    break
                }
                Thread.sleep(5)
            }
            assertEquals(2, kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }.size)

            vm.onQueryChange("turn on torch"); vm.onSubmit(); runCurrent()
            assertEquals(
                listOf(ChatTurn(true, "read notes", false, false), ChatTurn(false, "Your note says ", true, false)),
                recordedHistories.last(),
            )
            for (i in 0 until 200) {
                runCurrent()
                if (kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }.size >= 3) break
                Thread.sleep(5)
            }
        } finally {
            vmStore.clear()
            runCurrent()
            chatsDb.close()
        }
    }

    @Test fun replyTaintedBeforeTextKeepsWorkingCardAndSavesTaintedOnDone() = runTest(dispatcher) {
        val chatsDb = uniffi.nova_ffi.ChatsStore.openInMemory()
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val store = com.prajanova.agent.core.ChatStore(chatsDb, clock = { 1_000L })
            val events = kotlinx.coroutines.channels.Channel<TurnEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val fakeEngine = object : TurnEngine {
                override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
                    kotlinx.coroutines.flow.channelFlow {
                        for (ev in events) {
                            send(ev)
                            if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                        }
                    }
                override suspend fun cancel(turnId: Long) = Unit
            }

            val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    ChatViewModel(
                        settings, StubExecutor(), engine = fakeEngine,
                        compute = dispatcher, io = dispatcher, chatStore = store,
                    ) as T
            }
            val vm = androidx.lifecycle.ViewModelProvider(vmStore, factory)[ChatViewModel::class.java]
            runCurrent()
            vm.onQueryChange("read notes"); vm.onSubmit(); runCurrent()
            val chatId = vm.state.value.chatId!!

            events.send(TurnEvent.ReplyTainted)
            runCurrent()
            assertTrue((vm.state.value.thread.last() as ThreadItem.AgentItem).card is AgentCard.Working)

            events.send(TurnEvent.TextDelta("Secret answer."))
            events.send(TurnEvent.Done)
            runCurrent()

            val doneCard = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
            assertFalse(doneCard.running)
            assertEquals("Secret answer.", doneCard.text)
            assertTrue(doneCard.tainted)

            for (i in 0 until 200) {
                runCurrent()
                val saved = kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }
                if (saved.size >= 2) {
                    assertEquals("Secret answer.", saved[1].text)
                    assertTrue(saved[1].tainted)
                    break
                }
                Thread.sleep(5)
            }
            assertEquals(2, kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }.size)
        } finally {
            vmStore.clear()
            runCurrent()
            chatsDb.close()
        }
    }

    @Test fun routedThinkingIsSavedOnUserMessageWithoutChangingVisibleMessages() = runTest(dispatcher) {
        val chatsDb = uniffi.nova_ffi.ChatsStore.openInMemory()
        val vmStore = androidx.lifecycle.ViewModelStore()
        try {
            val store = com.prajanova.agent.core.ChatStore(chatsDb, clock = { 1_000L })
            val events = kotlinx.coroutines.channels.Channel<TurnEvent>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val fakeEngine = object : TurnEngine {
                override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
                    kotlinx.coroutines.flow.channelFlow {
                        for (ev in events) {
                            send(ev)
                            if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                        }
                    }
                override suspend fun cancel(turnId: Long) = Unit
            }

            val factory = object : androidx.lifecycle.ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                    ChatViewModel(
                        settings, StubExecutor(), engine = fakeEngine,
                        compute = dispatcher, io = dispatcher, chatStore = store,
                    ) as T
            }
            val vm = androidx.lifecycle.ViewModelProvider(vmStore, factory)[ChatViewModel::class.java]
            runCurrent()
            vm.onQueryChange("play arjit"); vm.onSubmit(); runCurrent()
            val chatId = vm.state.value.chatId!!

            events.send(TurnEvent.TextDelta("Playing."))
            events.send(TurnEvent.Done)
            runCurrent()

            val userMsg = vm.state.value.thread.first() as ThreadItem.UserMsg
            assertEquals("play arjit", userMsg.text)
            val doneCard = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
            assertEquals("Playing.", doneCard.text)

            var saved = emptyList<com.prajanova.agent.core.MessageEntity>()
            for (i in 0 until 200) {
                runCurrent()
                saved = kotlinx.coroutines.withContext(Dispatchers.IO) { store.messages(chatId) }
                if (saved.size >= 2) break
                Thread.sleep(5)
            }
            assertEquals(2, saved.size)
            assertEquals("play arjit", saved[0].text)
            assertEquals("Playing.", saved[1].text)
        } finally {
            vmStore.clear()
            runCurrent()
            chatsDb.close()
        }
    }
}
