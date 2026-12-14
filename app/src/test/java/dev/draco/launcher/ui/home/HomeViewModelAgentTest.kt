package dev.draco.launcher.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.exec.AssistantHandoff
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.StepExecutor
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.FakeAppSource
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.apps.appEntryOf
import dev.draco.launcher.settings.CloudProvider
import dev.draco.launcher.settings.SettingsRepository
import java.time.LocalDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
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

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelAgentTest {

    private class InMemoryPrefs : DataStore<Preferences> {
        private val state = MutableStateFlow(emptyPreferences())
        private val mutex = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            mutex.withLock { transform(state.value).also { state.value = it } }
    }

    private class FakeActions : AppActions {
        val launched = mutableListOf<AppEntry>()
        override fun launch(app: AppEntry) { launched += app }
        override fun openInfo(app: AppEntry) = Unit
        override fun uninstall(app: AppEntry) = Unit
    }

    private class FakeRouter : AgentRouter {
        var nextRoute: suspend (String, List<ChatTurn>, (Source) -> Unit) -> AgentOutcome =
            { _, _, _ -> AgentOutcome.Failure("unconfigured") }
        var nextCloud: suspend (String, List<ChatTurn>, (Source) -> Unit) -> AgentOutcome =
            { _, _, _ -> AgentOutcome.Failure("unconfigured") }

        val routeCalls = mutableListOf<Pair<String, List<ChatTurn>>>()
        val cloudCalls = mutableListOf<Pair<String, List<ChatTurn>>>()

        override suspend fun route(
            input: String,
            history: List<ChatTurn>,
            onProgress: (Source) -> Unit,
        ): AgentOutcome {
            routeCalls += input to history
            return nextRoute(input, history, onProgress)
        }

        override suspend fun askCloud(
            input: String,
            history: List<ChatTurn>,
            onProgress: (Source) -> Unit,
        ): AgentOutcome {
            cloudCalls += input to history
            return nextCloud(input, history, onProgress)
        }
    }

    private class FakeExecutor : StepExecutor {
        var nextPrepare: (List<ToolCall>) -> List<PreparedStep> = { emptyList() }
        var nextChosen: (ToolCall, ContactOption) -> PreparedStep = { _, _ -> PreparedStep.Unavailable("none") }
        val ran = mutableListOf<String>()

        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> =
            nextPrepare(calls)

        override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
            nextChosen(call, option)

        override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> =
            steps.map { step ->
                step.run().also { ran += it }
            }
    }

    private class FakeHandoff : AssistantHandoff {
        var geminiCalls = 0
        var sentText: String? = null
        override fun askGemini(): Boolean { geminiCalls++; return true }
        override fun sendToClaude(text: String): Boolean { sentText = text; return true }
    }

    private val dispatcher = StandardTestDispatcher()
    private val spotify = appEntryOf("Spotify", "com.spotify", "Main", 0L, false)
    private val maps = appEntryOf("Maps", "com.maps", "Main", 0L, false)

    private lateinit var settings: SettingsRepository
    private lateinit var actions: FakeActions
    private lateinit var router: FakeRouter
    private lateinit var executor: FakeExecutor
    private lateinit var handoff: FakeHandoff

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(InMemoryPrefs())
        actions = FakeActions()
        router = FakeRouter()
        executor = FakeExecutor()
        handoff = FakeHandoff()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun TestScope.vm(): HomeViewModel {
        val repo = AppRepository(FakeAppSource(listOf(spotify, maps)), backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(
            appRepository = repo,
            settingsRepository = settings,
            appActions = actions,
            launchStats = LaunchStats(InMemoryPrefs()),
            commandRouter = router,
            toolExecutor = executor,
            systemActions = handoff,
            clock = { LocalDateTime.of(2026, 12, 14, 9, 0) },
            compute = dispatcher,
        )
        runCurrent()
        return vm
    }

    @Test fun showsCloudLabelWhileWaiting() = runTest(dispatcher) {
        val gate = CompletableDeferred<AgentOutcome>()
        router.nextRoute = { _, _, onProgress ->
            onProgress(Source.CLOUD_CLAUDE)
            gate.await()
        }
        val vm = vm()
        vm.openComposer()
        vm.onQueryChange("what is love"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(AgentCard.Working("Asking Claude…"), vm.state.value.card)
        gate.complete(AgentOutcome.Answer("Baby don't hurt me", Source.CLOUD_CLAUDE, false))
        runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Answer)
    }

    @Test fun answerCardOffersAskClaude() = runTest(dispatcher) {
        settings.setCloudProvider(CloudProvider.CLAUDE)
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("Lima.", Source.NANO, canAskCloud = true) }
        val vm = vm()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        val card = vm.state.value.card as AgentCard.Answer
        assertTrue(card.canAskCloud)
        assertEquals("Claude", card.cloudName)
        assertEquals("Lima.", card.text)
        assertEquals("capital of peru", card.input)
    }

    @Test fun askCloudReplacesAnswer() = runTest(dispatcher) {
        settings.setCloudProvider(CloudProvider.CLAUDE)
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("Lima (nano).", Source.NANO, canAskCloud = true) }
        router.nextCloud = { _, _, onProgress ->
            onProgress(Source.CLOUD_CLAUDE)
            AgentOutcome.Answer("Lima (claude).", Source.CLOUD_CLAUDE, canAskCloud = false)
        }
        val vm = vm()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn1Id = vm.state.value.thread.last().turnId
        vm.onAskCloud(turn1Id); runCurrent()
        assertEquals(listOf("capital of peru"), router.cloudCalls.map { it.first })
        val card = vm.state.value.card as AgentCard.Answer
        assertEquals(Source.CLOUD_CLAUDE, card.source)
        assertEquals("Lima (claude).", card.text)
        assertFalse(card.canAskCloud)
    }

    @Test fun messageRequiresConfirm() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Text Mom (+123): hi", needsConfirm = true) { "Texting Mom" })
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertEquals(listOf("Text Mom (+123): hi"), confirm.lines)
        assertTrue(executor.ran.isEmpty())
        vm.onConfirm(vm.state.value.actionableTurnId!!); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
        assertEquals(AgentCard.Done("Texting Mom"), vm.state.value.card)
    }

    @Test fun cancelDoesNothing() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Confirm)
        vm.onCancelCard(vm.state.value.actionableTurnId!!); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "text mom hi"),
                ThreadItem.AgentItem(1L, AgentCard.Status("Cancelled")),
            ),
            vm.state.value.thread,
        )
        assertNull(vm.state.value.actionableTurnId)
    }

    @Test fun permissionFlowRerunsInput() = runTest(dispatcher) {
        var granted = false
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            if (!granted) {
                listOf(PreparedStep.Unavailable("Allow contacts", "android.permission.READ_CONTACTS"))
            } else {
                listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
            }
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val perm = vm.state.value.card as AgentCard.NeedsPermission
        assertEquals("android.permission.READ_CONTACTS", perm.permission)
        assertEquals("text mom hi", perm.input)

        granted = true
        vm.onPermissionResult(vm.state.value.actionableTurnId!!, true); runCurrent()
        assertEquals(2, router.routeCalls.size)
        assertEquals("text mom hi", router.routeCalls[1].first)
        assertTrue(vm.state.value.card is AgentCard.Confirm)
    }

    @Test fun permissionDeniedShowsFallback() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Unavailable("Allow contacts", "android.permission.READ_CONTACTS"))
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.NeedsPermission)
        vm.onPermissionResult(vm.state.value.actionableTurnId!!, false); runCurrent()
        val fb = vm.state.value.card as AgentCard.Fallback
        assertEquals("Allow contacts", fb.message)
        assertEquals("text mom hi", fb.input)
    }

    @Test fun failureShowsFallbackWithHandoff() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ -> AgentOutcome.Failure("I couldn't do that.") }
        val vm = vm()
        vm.onQueryChange("who is the walrus"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(AgentCard.Fallback("I couldn't do that.", "who is the walrus"), vm.state.value.card)
        vm.onSendToClaude()
        assertEquals("who is the walrus", handoff.sentText)
        vm.onAskGemini()
        assertEquals(1, handoff.geminiCalls)
    }

    @Test fun doneAutoDismisses() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("set_timer", mapOf("seconds" to "60"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Set timer for 1 min", needsConfirm = false) { "Timer set for 1 min" })
        }
        val vm = vm()
        vm.onQueryChange("timer 1 min"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(AgentCard.Done("Timer set for 1 min"), vm.state.value.card)
        advanceTimeBy(3001); runCurrent()
        assertEquals(AgentCard.Done("Timer set for 1 min", collapsed = true), vm.state.value.card)
        assertEquals(2, vm.state.value.thread.size)
    }

    @Test fun homeSubmitNeverOpensAppDirectly() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ -> AgentOutcome.Failure("nope") }
        val vm = vm()
        vm.openComposer()
        vm.onQueryChange("spoti"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(actions.launched.isEmpty())
        assertEquals(listOf("spoti"), router.routeCalls.map { it.first })
    }

    @Test fun threadAppendsUserBubbleThenAgentCard() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("Lima.", Source.NANO, false) }
        val vm = vm()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "capital of peru"),
                ThreadItem.AgentItem(1L, AgentCard.Answer("Lima.", Source.NANO, false, null, "capital of peru")),
            ),
            vm.state.value.thread,
        )
    }

    @Test fun historyPassedToRouterIsLastSixTurns() = runTest(dispatcher) {
        var count = 0
        router.nextRoute = { _, _, _ ->
            count++
            AgentOutcome.Answer("Reply $count", Source.NANO, false)
        }
        val vm = vm()
        repeat(5) { i ->
            vm.onQueryChange("Q${i + 1}"); runCurrent()
            vm.onSubmit(); runCurrent()
        }
        // Before Q5, thread had Q1, Reply 1, Q2, Reply 2, Q3, Reply 3, Q4, Reply 4 (8 turns).
        val lastHistory = router.routeCalls.last().second
        assertEquals(6, lastHistory.size)
        assertEquals(
            listOf(
                ChatTurn(true, "Q2"),
                ChatTurn(false, "Reply 2"),
                ChatTurn(true, "Q3"),
                ChatTurn(false, "Reply 3"),
                ChatTurn(true, "Q4"),
                ChatTurn(false, "Reply 4"),
            ),
            lastHistory,
        )
    }

    @Test fun homePressClearsThread() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("Lima.", Source.NANO, false) }
        val vm = vm()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.thread.isNotEmpty())
        vm.onHomePressed(); runCurrent()
        assertTrue(vm.state.value.thread.isEmpty())
        assertNull(vm.state.value.card)
    }

    @Test fun drawerEnterOpensTopMatch() = runTest(dispatcher) {
        val vm = vm()
        vm.openDrawer()
        vm.onQueryChange("ma"); runCurrent() // matches Maps
        vm.onSubmit(); runCurrent()
        assertEquals(listOf(maps), actions.launched)
        assertTrue(router.routeCalls.isEmpty())
    }

    @Test fun chooseContactPicksOptionAndRunsRemainingSteps() = runTest(dispatcher) {
        val momWork = ContactOption("Mom", "111", "Work")
        val momMobile = ContactOption("Mom", "222", "Mobile")
        val msgCall = ToolCall("message", mapOf("who" to "mom", "text" to "hi"))
        val timerCall = ToolCall("set_timer", mapOf("seconds" to "60"))
        router.nextRoute = { _, _, _ -> AgentOutcome.Actions(listOf(msgCall, timerCall), Source.LOCAL) }
        executor.nextPrepare = { calls ->
            calls.map { c ->
                if (c.tool == "message") PreparedStep.ChooseContact(c, listOf(momWork, momMobile))
                else PreparedStep.Ready("Set timer for 1 min", needsConfirm = false) { "Timer set for 1 min" }
            }
        }
        executor.nextChosen = { _, opt ->
            PreparedStep.Ready("Text ${opt.name} (${opt.number}): hi", needsConfirm = true) { "Texting ${opt.name}" }
        }
        val vm = vm()
        vm.onQueryChange("text mom hi and timer 1 min"); runCurrent()
        vm.onSubmit(); runCurrent()
        val choose = vm.state.value.card as AgentCard.ChooseContact
        assertEquals(listOf(momWork, momMobile), choose.options)
        assertEquals(1, choose.remaining.size)

        vm.onPickContact(vm.state.value.actionableTurnId!!, momMobile); runCurrent()
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertEquals(listOf("Text Mom (222): hi", "Set timer for 1 min"), confirm.lines)
    }

    @Test fun closeThreadClearsThreadAndClosesComposer() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("Lima.", Source.NANO, false) }
        val vm = vm()
        vm.openComposer()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(vm.state.value.thread.isNotEmpty())
        vm.closeThread(); runCurrent()
        assertTrue(vm.state.value.thread.isEmpty())
        assertFalse(vm.state.value.composerOpen)
        assertNull(vm.state.value.card)
    }

    @Test fun submittingWhilePreviousTurnInFlightStopsOldSpinnerAndKeepsNewReply() = runTest(dispatcher) {
        val gate1 = CompletableDeferred<AgentOutcome>()
        val gate2 = CompletableDeferred<AgentOutcome>()
        var callCount = 0
        router.nextRoute = { input, _, _ ->
            callCount++
            if (input == "first") gate1.await() else gate2.await()
        }
        val vm = vm()
        vm.onQueryChange("first"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "first"),
                ThreadItem.AgentItem(1L, AgentCard.Working("Thinking…")),
            ),
            vm.state.value.thread,
        )

        vm.onQueryChange("second"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "first"),
                ThreadItem.AgentItem(1L, AgentCard.Status("Stopped")),
                ThreadItem.UserMsg(2L, "second"),
                ThreadItem.AgentItem(2L, AgentCard.Working("Thinking…")),
            ),
            vm.state.value.thread,
        )

        gate2.complete(AgentOutcome.Answer("Second reply", Source.NANO, false))
        runCurrent()
        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "first"),
                ThreadItem.AgentItem(1L, AgentCard.Status("Stopped")),
                ThreadItem.UserMsg(2L, "second"),
                ThreadItem.AgentItem(2L, AgentCard.Answer("Second reply", Source.NANO, false, null, "second")),
            ),
            vm.state.value.thread,
        )
        assertEquals(2, callCount)
    }

    @Test fun callbacksTargetSpecificTurnAndIgnoreSupersededPendingCards() = runTest(dispatcher) {
        settings.setCloudProvider(CloudProvider.CLAUDE)
        router.nextRoute = { input, _, _ ->
            when (input) {
                "capital of peru" -> AgentOutcome.Answer("Lima (nano)", Source.NANO, canAskCloud = true)
                else -> AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to input, "text" to "hi"))), Source.LOCAL)
            }
        }
        router.nextCloud = { _, _, _ ->
            AgentOutcome.Answer("Lima (claude)", Source.CLOUD_CLAUDE, canAskCloud = false)
        }
        executor.nextPrepare = { calls ->
            val who = calls.first().args["who"].orEmpty()
            listOf(PreparedStep.Ready("Text $who: hi", needsConfirm = true) { "Texting $who" })
        }
        val vm = vm()
        vm.onQueryChange("capital of peru"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn1Id = vm.state.value.thread.last().turnId

        vm.onQueryChange("mom"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn2Id = vm.state.value.thread.last().turnId

        vm.onQueryChange("dad"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn3Id = vm.state.value.thread.last().turnId
        assertEquals(turn3Id, vm.state.value.actionableTurnId)

        // Superseded pending card (turn 2) cannot be confirmed or cancelled.
        vm.onConfirm(turn2Id); runCurrent()
        vm.onCancelCard(turn2Id); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue((vm.state.value.thread.last() as ThreadItem.AgentItem).card is AgentCard.Confirm)

        // Ask Claude on older Answer (turn 1) updates turn 1, not turn 3.
        vm.onAskCloud(turn1Id); runCurrent()
        val turn1Card = (vm.state.value.thread[1] as ThreadItem.AgentItem).card as AgentCard.Answer
        assertEquals("Lima (claude)", turn1Card.text)
        assertEquals(Source.CLOUD_CLAUDE, turn1Card.source)
        val turn3Card = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Confirm
        assertEquals(listOf("Text dad: hi"), turn3Card.lines)
    }

    @Test fun doubleTapConfirmRunsActionOnlyOnce() = runTest(dispatcher) {
        val gate = CompletableDeferred<String>()
        var runs = 0
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) {
                runs++
                gate.await()
            })
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turnId = vm.state.value.actionableTurnId!!

        vm.onConfirm(turnId)
        vm.onConfirm(turnId)
        runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Working)
        vm.onConfirm(turnId)
        runCurrent()

        gate.complete("Texting Mom")
        runCurrent()
        assertEquals(1, runs)
        assertEquals(listOf("Texting Mom"), executor.ran)
        assertEquals(AgentCard.Done("Texting Mom"), vm.state.value.card)
    }

    @Test fun multipleChooseContactStepsCarryReadyStepsWithoutRepreparing() = runTest(dispatcher) {
        val momWork = ContactOption("Mom", "111", "Work")
        val momMobile = ContactOption("Mom", "222", "Mobile")
        val dadHome = ContactOption("Dad", "333", "Home")
        val dadCell = ContactOption("Dad", "444", "Cell")
        val timerCall = ToolCall("set_timer", mapOf("seconds" to "60"))
        val momCall = ToolCall("message", mapOf("who" to "mom", "text" to "hi"))
        val dadCall = ToolCall("message", mapOf("who" to "dad", "text" to "yo"))
        var prepareCalls = 0
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(timerCall, momCall, dadCall), Source.LOCAL)
        }
        executor.nextPrepare = { calls ->
            prepareCalls++
            calls.map { c ->
                when (c.args["who"]) {
                    "mom" -> PreparedStep.ChooseContact(c, listOf(momWork, momMobile))
                    "dad" -> PreparedStep.ChooseContact(c, listOf(dadHome, dadCell))
                    else -> PreparedStep.Ready("Set timer for 1 min", needsConfirm = false) { "Timer set for 1 min" }
                }
            }
        }
        executor.nextChosen = { call, opt ->
            val text = call.args["text"].orEmpty()
            PreparedStep.Ready("Text ${opt.name} (${opt.number}): $text", needsConfirm = true) { "Texting ${opt.name}" }
        }
        val vm = vm()
        vm.onQueryChange("timer 1 min and text mom hi and text dad yo"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turnId = vm.state.value.actionableTurnId!!
        val choose1 = vm.state.value.card as AgentCard.ChooseContact
        assertEquals(listOf(momWork, momMobile), choose1.options)
        assertEquals(1, prepareCalls)

        vm.onPickContact(turnId, momMobile); runCurrent()
        val choose2 = vm.state.value.card as AgentCard.ChooseContact
        assertEquals(listOf(dadHome, dadCell), choose2.options)
        assertEquals(1, prepareCalls)

        vm.onPickContact(turnId, dadCell); runCurrent()
        assertEquals(1, prepareCalls)
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertEquals(
            listOf("Set timer for 1 min", "Text Mom (222): hi", "Text Dad (444): yo"),
            confirm.lines,
        )

        vm.onConfirm(turnId); runCurrent()
        assertEquals(listOf("Timer set for 1 min", "Texting Mom", "Texting Dad"), executor.ran)
    }

    @Test fun cancelAndDoneCollapseKeepUserBubbleInThread() = runTest(dispatcher) {
        router.nextRoute = { input, _, _ ->
            if (input == "text mom hi") {
                AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
            } else {
                AgentOutcome.Actions(listOf(ToolCall("set_timer", mapOf("seconds" to "60"))), Source.LOCAL)
            }
        }
        executor.nextPrepare = { calls ->
            if (calls.first().tool == "message") {
                listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
            } else {
                listOf(PreparedStep.Ready("Set timer for 1 min", needsConfirm = false) { "Timer set for 1 min" })
            }
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        vm.onCancelCard(vm.state.value.actionableTurnId!!); runCurrent()

        vm.onQueryChange("timer 1 min"); runCurrent()
        vm.onSubmit(); runCurrent()
        advanceTimeBy(3001); runCurrent()

        assertEquals(
            listOf(
                ThreadItem.UserMsg(1L, "text mom hi"),
                ThreadItem.AgentItem(1L, AgentCard.Status("Cancelled")),
                ThreadItem.UserMsg(2L, "timer 1 min"),
                ThreadItem.AgentItem(2L, AgentCard.Done("Timer set for 1 min", collapsed = true)),
            ),
            vm.state.value.thread,
        )
    }
}
