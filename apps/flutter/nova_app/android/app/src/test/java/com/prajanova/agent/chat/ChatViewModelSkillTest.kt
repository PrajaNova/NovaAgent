package com.prajanova.agent.chat

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.core.Skill
import com.prajanova.agent.core.SkillCatalog
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import uniffi.nova_ffi.ChatsStore
import uniffi.nova_ffi.TurnSource

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModelSkillTest {

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class StubExecutor : StepExecutor {
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> = emptyList()
        override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
            PreparedStep.Unavailable("stub")
        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> = emptyList()
    }

    private data class RecordedRun(
        val input: String,
        val source: TurnSource?,
        val pickedSkill: String?,
    )

    private val rewriteSkill = Skill(
        id = "rewrite",
        name = "Rewrite",
        description = "Fix and rewrite your text.",
        tools = emptyList(),
        body = "1. Rewrite the text clearly.",
        pickable = true,
        hint = "Paste text, and say how…",
    )

    private val catalog = SkillCatalog(
        listOf(
            rewriteSkill,
            Skill(
                id = "alarms_timers",
                name = "Alarms",
                description = "Set alarms.",
                tools = listOf("clock"),
                body = "1. Call clock.",
                pickable = false,
                hint = null,
            ),
        ),
    )

    private val dispatcher = StandardTestDispatcher()
    private lateinit var settings: SettingsRepository
    private lateinit var recorded: MutableList<RecordedRun>
    private lateinit var fakeEngine: TurnEngine

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(InMemoryPrefs())
        recorded = mutableListOf()
        fakeEngine = object : TurnEngine {
            override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> =
                run(turnId, input, history, hosted = false, source = null, pickedSkill = null)

            override fun run(
                turnId: Long,
                input: String,
                history: List<ChatTurn>,
                hosted: Boolean,
                source: TurnSource?,
                pickedSkill: String?,
            ): Flow<TurnEvent> = flow {
                recorded += RecordedRun(input, source, pickedSkill)
                emit(TurnEvent.TextDelta("Done."))
                emit(TurnEvent.Done)
            }

            override suspend fun cancel(turnId: Long) = Unit
        }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    private suspend fun TestScope.waitSavedMessages(store: ChatStore, chatId: String, count: Int) {
        for (i in 0 until 200) {
            runCurrent()
            val saved = withContext(Dispatchers.IO) { store.messages(chatId) }
            if (saved.size >= count) return
            Thread.sleep(5)
        }
    }

    private fun factory(store: ChatStore) = object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            ChatViewModel(
                settingsRepository = settings,
                toolExecutor = StubExecutor(),
                engine = fakeEngine,
                compute = dispatcher,
                io = dispatcher,
                chatStore = store,
                skills = catalog,
            ) as T
    }

    @Test
    fun setChatSkill_beforeFirstMessage_isUsedForFirstTurn() = runTest(dispatcher) {
        val db = ChatsStore.openInMemory()
        val vmStore = ViewModelStore()
        try {
            val store = ChatStore(db, clock = { 1_000L })
            val vm = ViewModelProvider(vmStore, factory(store))[ChatViewModel::class.java]
            runCurrent()

            assertNull(vm.state.value.chatId)
            vm.setChatSkill("rewrite")
            runCurrent()
            assertEquals(rewriteSkill, vm.state.value.chatSkill)

            vm.submitText("fix this")
            runCurrent()

            assertEquals(listOf(RecordedRun("fix this", TurnSource.BRAIN, "rewrite")), recorded)
            val chatId = vm.state.value.chatId!!
            waitSavedMessages(store, chatId, 2)

            val savedChat = withContext(Dispatchers.IO) { db.allChats().find { it.id == chatId } }
            assertEquals("rewrite", savedChat?.skill)
            val savedMessages = withContext(Dispatchers.IO) { store.messages(chatId) }
            assertNull(savedMessages[0].skillId)
            assertEquals("rewrite", savedMessages[1].skillId)
            val agentCard = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
            assertEquals("rewrite", agentCard.skillId)
        } finally {
            vmStore.clear()
            runCurrent()
            db.close()
        }
    }

    @Test
    fun rerunOfTypedTurn_keepsSkill_otherRerunsDoNot() = runTest(dispatcher) {
        val db = ChatsStore.openInMemory()
        val vmStore = ViewModelStore()
        try {
            val store = ChatStore(db, clock = { 1_000L })
            val vm = ViewModelProvider(vmStore, factory(store))[ChatViewModel::class.java]
            runCurrent()

            vm.setChatSkill("rewrite")
            vm.submitText("fix this")
            runCurrent()
            val typedTurn = (vm.state.value.thread.last() as ThreadItem.AgentItem).turnId

            // A retry or a re-run after a permission calls runTurn with no source.
            vm.runTurn(typedTurn, "fix this", emptyList())
            runCurrent()
            assertEquals(RecordedRun("fix this", null, "rewrite"), recorded.last())

            vm.runTurn(typedTurn + 1_000, "not typed", emptyList())
            runCurrent()
            assertEquals(RecordedRun("not typed", null, null), recorded.last())
        } finally {
            vmStore.clear()
            runCurrent()
            db.close()
        }
    }

    @Test
    fun newChat_clearsSkill() = runTest(dispatcher) {
        val db = ChatsStore.openInMemory()
        val vmStore = ViewModelStore()
        try {
            val store = ChatStore(db, clock = { 1_000L })
            val vm = ViewModelProvider(vmStore, factory(store))[ChatViewModel::class.java]
            runCurrent()

            vm.setChatSkill("rewrite")
            vm.submitText("first")
            runCurrent()
            val firstChatId = vm.state.value.chatId!!
            waitSavedMessages(store, firstChatId, 2)

            vm.closeThread()
            runCurrent()
            assertNull(vm.state.value.chatSkill)

            vm.submitText("second")
            runCurrent()
            assertEquals(RecordedRun("second", TurnSource.BRAIN, null), recorded.last())
            val secondChatId = vm.state.value.chatId!!
            waitSavedMessages(store, secondChatId, 2)

            val savedChat = withContext(Dispatchers.IO) { db.allChats().find { it.id == secondChatId } }
            assertNull(savedChat?.skill)
            val savedMessages = withContext(Dispatchers.IO) { store.messages(secondChatId) }
            assertNull(savedMessages[1].skillId)
        } finally {
            vmStore.clear()
            runCurrent()
            db.close()
        }
    }

    @Test
    fun unknownSavedSkill_showsNull() = runTest(dispatcher) {
        val db = ChatsStore.openInMemory()
        val vmStore = ViewModelStore()
        try {
            val store = ChatStore(db, clock = { 1_000L })
            val vm1 = ViewModelProvider(vmStore, factory(store))["vm1", ChatViewModel::class.java]
            runCurrent()
            vm1.submitText("hello")
            runCurrent()
            val chatId = vm1.state.value.chatId!!
            waitSavedMessages(store, chatId, 2)
            withContext(Dispatchers.IO) { store.setSkill(chatId, "gone") }

            val vm2 = ViewModelProvider(vmStore, factory(store))["vm2", ChatViewModel::class.java]
            runCurrent()
            vm2.openChat(chatId)
            for (i in 0 until 200) {
                runCurrent()
                if (vm2.state.value.chatId == chatId) break
                Thread.sleep(5)
            }
            assertEquals(chatId, vm2.state.value.chatId)
            assertNull(vm2.state.value.chatSkill)

            vm2.submitText("next")
            runCurrent()
            assertEquals(RecordedRun("next", TurnSource.BRAIN, null), recorded.last())
        } finally {
            vmStore.clear()
            runCurrent()
            db.close()
        }
    }

    @Test
    fun bubbleTurn_hasNoPickedSkill() = runTest(dispatcher) {
        val db = ChatsStore.openInMemory()
        val vmStore = ViewModelStore()
        try {
            val store = ChatStore(db, clock = { 1_000L })
            val vm = ViewModelProvider(vmStore, factory(store))[ChatViewModel::class.java]
            runCurrent()

            vm.setChatSkill("rewrite")
            vm.setBubbleActive(true)
            vm.submitVoice("what is the time")
            runCurrent()

            assertEquals(listOf(RecordedRun("what is the time", TurnSource.BUBBLE, null)), recorded)
            assertEquals(rewriteSkill, vm.state.value.chatSkill)
            val chatId = vm.state.value.chatId!!
            waitSavedMessages(store, chatId, 2)
            val savedMessages = withContext(Dispatchers.IO) { store.messages(chatId) }
            assertNull(savedMessages[1].skillId)
        } finally {
            vmStore.clear()
            runCurrent()
            db.close()
        }
    }
}
