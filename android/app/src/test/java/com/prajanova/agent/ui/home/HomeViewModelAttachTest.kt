package com.prajanova.agent.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.prajanova.agent.agent.ChatTurn
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.TurnEngine
import com.prajanova.agent.agent.TurnEvent
import com.prajanova.agent.agent.exec.ContactOption
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.StepExecutor
import com.prajanova.agent.apps.AppActions
import com.prajanova.agent.apps.AppEntry
import com.prajanova.agent.apps.AppRepository
import com.prajanova.agent.apps.FakeAppSource
import com.prajanova.agent.apps.LaunchStats
import com.prajanova.agent.attach.AttachResult
import com.prajanova.agent.attach.Attachment
import com.prajanova.agent.attach.Attachments
import com.prajanova.agent.settings.SettingsRepository
import java.io.File
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelAttachTest {
    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences) =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private object NoActions : AppActions {
        override fun launch(app: AppEntry) = Unit
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    private object NoSteps : StepExecutor {
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime) = emptyList<PreparedStep>()
        override fun prepareChosen(call: ToolCall, option: ContactOption) = PreparedStep.Unavailable("none")
        override suspend fun runAll(steps: List<PreparedStep.Ready>) = emptyList<String>()
    }

    private class Asked(val input: String, val history: List<ChatTurn>, val file: String?, val isNew: Boolean)

    private val asked = mutableListOf<Asked>()
    private val cancelled = mutableListOf<Long>()
    private val deleted = mutableListOf<String>()
    private val dispatcher = StandardTestDispatcher()

    private val engine = object : TurnEngine {
        private fun reply(input: String) = flow {
            if (input == "read") emit(TurnEvent.Status("Reading part 1 of 2…"))
            if (input == "hang" || input == "read") awaitCancellation()
            if (input == "fail") return@flow emit(TurnEvent.Failed("x", retryable = true))
            emit(TurnEvent.TextDelta("re: $input"))
            emit(TurnEvent.Done)
        }
        override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> {
            asked += Asked(input, history, null, false)
            return reply(input)
        }
        override fun runAttachment(turnId: Long, input: String, history: List<ChatTurn>, attachment: Attachment, isNew: Boolean): Flow<TurnEvent> {
            asked += Asked(input, history, attachment.name, isNew)
            return reply(input)
        }
        override suspend fun cancel(turnId: Long) { cancelled += turnId }
    }

    private val store = object : Attachments {
        override suspend fun open(uri: String) =
            if (uri == "bad") AttachResult.Failed("no") else AttachResult.Ok(Attachment(uri, Attachment.Kind.TEXT, File(uri)))
        override fun delete(attachment: Attachment) { deleted += attachment.name }
    }

    @Before fun setUp() { Dispatchers.setMain(dispatcher) }
    @After fun tearDown() { Dispatchers.resetMain() }

    private fun TestScope.vm(): HomeViewModel {
        val repo = AppRepository(FakeAppSource(emptyList()), backgroundScope, dispatcher).also { it.start() }
        return HomeViewModel(
            repo, SettingsRepository(InMemoryPrefs()), NoActions, LaunchStats(InMemoryPrefs()), NoSteps, engine,
            compute = dispatcher, io = dispatcher, uptimeMs = { testScheduler.currentTime }, attachments = store,
        ).also { runCurrent() }
    }

    private fun TestScope.say(vm: HomeViewModel, text: String) { vm.submitVoice(text); runCurrent() }
    private fun TestScope.attach(vm: HomeViewModel, uri: String) { vm.attach(uri); runCurrent() }

    @Test fun summariseSendsTheFileAndLaterQuestionsStayOnIt() = runTest(dispatcher) {
        val vm = vm()
        say(vm, "hello")
        attach(vm, "a.txt")
        assertTrue(vm.state.value.attachmentIsNew)
        vm.summariseAttachment(); runCurrent()
        assertEquals("a.txt", (vm.state.value.thread.filterIsInstance<ThreadItem.UserMsg>().last()).attachment)
        say(vm, "how much?")

        assertEquals(listOf(null, "a.txt", "a.txt"), asked.map { it.file })
        assertEquals(listOf(false, true, false), asked.map { it.isNew })
        assertEquals("Summarise this", asked[1].input)
        assertTrue("talk from before the file stays out", asked[1].history.isEmpty())
        assertEquals(listOf("Summarise this", "re: Summarise this"), asked[2].history.map { it.text })
        assertNull("nothing to send without words now", vm.submitVoice(" "))
    }

    @Test fun anotherFileReplacesTheFirstAndDoesNotSeeItsAnswers() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt"); say(vm, "q")
        attach(vm, "b.txt"); say(vm, "q")
        assertEquals(listOf("a.txt"), deleted)
        assertEquals("b.txt", asked.last().file)
        assertTrue(asked.last().history.isEmpty())
    }

    @Test fun removingStopsTheTurnReadingItAndGoesBackToNormalChat() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt"); say(vm, "hang")
        vm.removeAttachment(); runCurrent()
        assertEquals(1, cancelled.size)
        assertEquals(listOf("a.txt"), deleted)
        assertNull(vm.state.value.attachment)
        say(vm, "hi")
        assertNull(asked.last().file)
    }

    @Test fun theFileGoesWithItsChatButAnUnsentOneSurvivesHome() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt")
        vm.onHomePressed(); runCurrent()
        assertEquals("a.txt", vm.state.value.attachment?.name)
        say(vm, "q")
        vm.onHomePressed(); runCurrent()
        assertNull(vm.state.value.attachment)
        assertEquals(listOf("a.txt"), deleted)
        attach(vm, "b.txt"); say(vm, "q")
        vm.closeThread(); runCurrent()
        assertEquals(listOf("a.txt", "b.txt"), deleted)
    }

    @Test fun aLongReadCanBeStoppedAndTheFileStays() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt"); say(vm, "read")
        val item = vm.state.value.thread.last() as ThreadItem.AgentItem
        assertEquals(AgentCard.Working("Reading part 1 of 2…", canStop = true), item.card)
        assertEquals(item.turnId, vm.state.value.actionableTurnId)
        vm.onCancelCard(item.turnId); runCurrent()
        assertEquals(listOf(item.turnId), cancelled)
        assertTrue((vm.state.value.thread.last() as ThreadItem.AgentItem).card is AgentCard.Status)
        assertEquals("a.txt", vm.state.value.attachment?.name)
    }

    @Test fun retryReadsTheSameFile() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt"); say(vm, "fail")
        vm.onRetry(vm.state.value.thread.last().turnId); runCurrent()
        assertEquals(listOf("a.txt", "a.txt"), asked.map { it.file })
        assertTrue(asked.last().isNew)
    }

    @Test fun aFileThatCannotBeReadSaysWhyAndKeepsTheOldOne() = runTest(dispatcher) {
        val vm = vm()
        attach(vm, "a.txt"); attach(vm, "bad")
        assertEquals("no", vm.state.value.attachError)
        assertEquals("a.txt", vm.state.value.attachment?.name)
        assertTrue(deleted.isEmpty())
    }
}
