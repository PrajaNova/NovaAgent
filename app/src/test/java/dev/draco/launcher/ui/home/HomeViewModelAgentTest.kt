package dev.draco.launcher.ui.home

import android.Manifest
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.draco.launcher.autoPromptKey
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
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.agent.exec.AssistantHandoff
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.StepExecutor
import dev.draco.launcher.agent.tools.SHIZUKU_PERMISSION
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.FakeAppSource
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.apps.appEntryOf
import dev.draco.launcher.settings.Brain
import dev.draco.launcher.settings.CloudProvider
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.ui.chat.ChatMedia
import dev.draco.launcher.ui.chat.Markdown
import dev.draco.launcher.ui.chat.MdBlock
import dev.draco.launcher.ui.chat.MdBlockList
import java.time.LocalDateTime
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import dev.draco.launcher.voice.VisibleVoiceCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

    /**
     * Inputs with a [script] stream its events (a turn ends on Done/Failed); any other input runs the
     * on-device path through [router], like [dev.draco.launcher.agent.AgentEngine] does.
     */
    private class FakeEngine(private val router: FakeRouter) : TurnEngine {
        data class Answer(val turnId: Long, val req: AcpEvent.PermissionRequest, val optionId: String?, val rememberKey: String?)

        val scripts = mutableMapOf<String, Channel<TurnEvent>>()
        val runs = mutableListOf<Pair<Long, String>>()
        val brains = mutableListOf<Brain>()
        val cancels = mutableListOf<Long>()
        val answers = mutableListOf<Answer>()
        val toolAwaitingEvents = mutableListOf<Pair<Long, Boolean>>()
        val awaitingToolByTurn = mutableMapOf<Long, Boolean>()

        override fun setToolAwaitingApproval(turnId: Long, awaiting: Boolean) {
            if (awaitingToolByTurn[turnId] == awaiting) return
            awaitingToolByTurn[turnId] = awaiting
            toolAwaitingEvents += turnId to awaiting
        }

        fun script(input: String): Channel<TurnEvent> = Channel<TurnEvent>(Channel.UNLIMITED).also { scripts[input] = it }

        override fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
            runs += turnId to input
            brains += brain
            val script = scripts[input]
            if (script != null) {
                for (ev in script) {
                    send(ev)
                    if (ev is TurnEvent.Done || ev is TurnEvent.Failed) break
                }
                return@channelFlow
            }
            val outcome = router.route(input, history) { src ->
                val label = when (src) {
                    Source.NANO -> "Thinking…"
                    Source.CLOUD_CLAUDE -> "Asking Claude…"
                    Source.CLOUD_GEMINI -> "Asking Gemini…"
                    else -> null
                }
                label?.let { trySend(TurnEvent.Status(it)) }
            }
            send(TurnEvent.LocalOutcome(outcome))
            send(TurnEvent.Done)
        }

        override suspend fun answerPermission(
            turnId: Long,
            req: AcpEvent.PermissionRequest,
            optionId: String?,
            rememberKey: String?,
        ) {
            answers += Answer(turnId, req, optionId, rememberKey)
        }

        override suspend fun cancel(turnId: Long) {
            cancels += turnId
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
    private lateinit var engine: FakeEngine

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        settings = SettingsRepository(InMemoryPrefs())
        actions = FakeActions()
        router = FakeRouter()
        executor = FakeExecutor()
        handoff = FakeHandoff()
        engine = FakeEngine(router)
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun TestScope.vm(
        mainDispatcher: kotlinx.coroutines.CoroutineDispatcher = dispatcher,
        computeDispatcher: kotlinx.coroutines.CoroutineDispatcher = mainDispatcher,
        parseMarkdown: (String) -> List<MdBlock> = Markdown::parse,
    ): HomeViewModel {
        val repo = AppRepository(FakeAppSource(listOf(spotify, maps)), backgroundScope, mainDispatcher)
        repo.start()
        val vm = HomeViewModel(
            appRepository = repo,
            settingsRepository = settings,
            appActions = actions,
            launchStats = LaunchStats(InMemoryPrefs()),
            commandRouter = router,
            toolExecutor = executor,
            systemActions = handoff,
            engine = engine,
            clock = { LocalDateTime.of(2026, 12, 14, 9, 0) },
            compute = computeDispatcher,
            io = mainDispatcher,
            uptimeMs = { testScheduler.currentTime },
            parseMarkdown = parseMarkdown,
        )
        runCurrent()
        return vm
    }

    /** A permission tap once the buttons are armed. */
    private fun TestScope.choose(vm: HomeViewModel, turnId: Long, choice: PermissionChoice) {
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onPermissionChoice(turnId, choice)
    }

    private fun TestScope.confirmTool(vm: HomeViewModel, turnId: Long) {
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onConfirm(turnId)
    }

    private fun TestScope.pickToolContact(vm: HomeViewModel, turnId: Long, option: ContactOption) {
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onPickContact(turnId, option)
    }

    private fun TestScope.cancelTool(vm: HomeViewModel, turnId: Long) {
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onCancelCard(turnId)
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
        confirmTool(vm, vm.state.value.actionableTurnId!!); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
        assertEquals(AgentCard.Done("Texting Mom"), vm.state.value.card)
    }

    @Test fun standaloneConfirmIgnoresEarlyTap() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn = vm.state.value.actionableTurnId!!
        assertEquals(testScheduler.currentTime, (vm.state.value.card as AgentCard.Confirm).shownAtMs)
        vm.onConfirm(turn); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue(vm.state.value.card is AgentCard.Confirm)
        advanceTimeBy(1)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
    }

    @Test fun standaloneConfirmRestampedOnResume() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn = vm.state.value.actionableTurnId!!
        advanceTimeBy(PERMISSION_ARM_MS * 5)
        vm.onResumed(); runCurrent()
        assertEquals(testScheduler.currentTime, (vm.state.value.card as AgentCard.Confirm).shownAtMs)
        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
    }

    @Test fun pickedContactMessageCardStaysTapOnly() = runTest(dispatcher) {
        val momWork = ContactOption("Mom", "111", "Work")
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { calls -> listOf(PreparedStep.ChooseContact(calls.first(), listOf(momWork))) }
        executor.nextChosen = { _, opt ->
            PreparedStep.Ready("Text ${opt.name}: hi", needsConfirm = true) { "Texting ${opt.name}" }
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn = vm.state.value.actionableTurnId!!
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onPickContact(turn, momWork); runCurrent()
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertTrue(confirm.cancelPrimary)
        assertFalse(confirm.voiceConfirmable)
        advanceTimeBy(PERMISSION_ARM_MS * 2)
        val cardId = (vm.visibleVoiceCard() as VisibleVoiceCard.Confirm).cardId
        assertFalse(vm.confirmFromVoice(turn, cardId))
        assertTrue(executor.ran.isEmpty())
    }

    @Test fun standaloneChooseContactIgnoresEarlyTap() = runTest(dispatcher) {
        val momWork = ContactOption("Mom", "111", "Work")
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { calls -> listOf(PreparedStep.ChooseContact(calls.first(), listOf(momWork))) }
        executor.nextChosen = { _, opt ->
            PreparedStep.Ready("Text ${opt.name}: hi", needsConfirm = true) { "Texting ${opt.name}" }
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        val turn = vm.state.value.actionableTurnId!!
        vm.onPickContact(turn, momWork); runCurrent()
        assertTrue(vm.state.value.card is AgentCard.ChooseContact)
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onPickContact(turn, momWork); runCurrent()
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertEquals(testScheduler.currentTime, confirm.shownAtMs)
    }

    @Test fun standaloneNeedsPermissionStampedAndRestampedOnResume() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = {
            listOf(PreparedStep.Unavailable("Allow contacts", "android.permission.READ_CONTACTS"))
        }
        val vm = vm()
        vm.onQueryChange("text mom hi"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertEquals(testScheduler.currentTime, (vm.state.value.card as AgentCard.NeedsPermission).shownAtMs)
        advanceTimeBy(PERMISSION_ARM_MS * 3)
        vm.onResumed(); runCurrent()
        assertEquals(testScheduler.currentTime, (vm.state.value.card as AgentCard.NeedsPermission).shownAtMs)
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
        advanceTimeBy(PERMISSION_ARM_MS) // tap guard on standalone cards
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

        pickToolContact(vm, vm.state.value.actionableTurnId!!, momMobile); runCurrent()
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

        confirmTool(vm, turnId)
        vm.onConfirm(turnId)
        runCurrent()
        assertTrue(vm.state.value.card is AgentCard.Working)
        advanceTimeBy(PERMISSION_ARM_MS) // tap guard on standalone cards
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

        pickToolContact(vm, turnId, momMobile); runCurrent()
        val choose2 = vm.state.value.card as AgentCard.ChooseContact
        assertEquals(listOf(dadHome, dadCell), choose2.options)
        assertEquals(1, prepareCalls)

        pickToolContact(vm, turnId, dadCell); runCurrent()
        assertEquals(1, prepareCalls)
        val confirm = vm.state.value.card as AgentCard.Confirm
        assertEquals(
            listOf("Set timer for 1 min", "Text Mom (222): hi", "Text Dad (444): yo"),
            confirm.lines,
        )

        confirmTool(vm, turnId); runCurrent()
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
        advanceTimeBy(PERMISSION_ARM_MS) // tap guard on standalone cards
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

    // ---- Stage 2: streaming agent turns ----

    private fun shellPermission(command: String, id: Int = 7) = AcpEvent.PermissionRequest(
        requestId = JsonPrimitive(id),
        toolCall = AcpEvent.ToolCall(
            id = "tc$id",
            title = "phone_shell",
            kind = "execute",
            status = "pending",
            rawInput = buildJsonObject { put("command", command) },
        ),
        options = listOf(
            PermissionOption("allow-1", "Allow", "allow_once"),
            PermissionOption("always-1", "Always", "allow_always"),
            PermissionOption("deny-1", "Deny", "reject_once"),
        ),
    )

    private fun HomeViewModel.cardOf(turnId: Long): AgentCard =
        (state.value.thread.last { it is ThreadItem.AgentItem && it.turnId == turnId } as ThreadItem.AgentItem).card

    private fun TestScope.send(vm: HomeViewModel, text: String): Long {
        vm.onQueryChange(text); runCurrent()
        vm.onSubmit(); runCurrent()
        return vm.state.value.thread.last().turnId
    }

    @Test fun streamingAccumulatesText() = runTest(dispatcher) {
        val script = engine.script("hi agy")
        val vm = vm()
        val turn = send(vm, "hi agy")
        script.send(TurnEvent.TextDelta("Hel")); runCurrent()
        script.send(TurnEvent.TextDelta("lo")); runCurrent()
        advanceTimeBy(HomeViewModel.MARKDOWN_THROTTLE_MS); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("Hello", card.text)
        assertTrue(card.running)
        script.send(TurnEvent.Done); runCurrent()
        val done = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("Hello", done.text)
        assertFalse(done.running)
    }

    @Test fun thoughtsAndMediaKeptSeparateFromText() = runTest(dispatcher) {
        val script = engine.script("think")
        val vm = vm()
        val turn = send(vm, "think")
        script.send(TurnEvent.Thought("pondering")); runCurrent()
        script.send(TurnEvent.TextDelta("Answer")); runCurrent()
        script.send(
            TurnEvent.Media(dev.draco.launcher.agent.acp.ContentBlock.ResourceLink("file:///sdcard/a.pdf", "a.pdf")),
        ); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("Answer", card.text)
        assertEquals("pondering", card.thoughts)
        assertEquals(listOf("a.pdf"), card.media.map { it.label })
    }

    @Test fun progressRowsUpdateInPlace() = runTest(dispatcher) {
        val script = engine.script("find pdfs")
        val vm = vm()
        val turn = send(vm, "find pdfs")
        script.send(TurnEvent.Progress("id1", "Searching", "in_progress")); runCurrent()
        script.send(TurnEvent.Progress("id2", "Reading", "in_progress")); runCurrent()
        script.send(TurnEvent.Progress("id1", "Searching", "completed")); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(listOf("id1", "id2"), card.progress.map { it.id })
        assertEquals("completed", card.progress.first().status)
        assertEquals("Searching", card.progress.first().title)
    }

    @Test fun newMessageStopsRunningTurn() = runTest(dispatcher) {
        val s1 = engine.script("first")
        val s2 = engine.script("second")
        val vm = vm()
        val t1 = send(vm, "first")
        s1.send(TurnEvent.TextDelta("one")); runCurrent()
        val t2 = send(vm, "second")
        assertEquals(listOf(t1), engine.cancels)
        val c1 = vm.cardOf(t1) as AgentCard.Stream
        assertEquals("Stopped", c1.status)
        assertFalse(c1.running)
        // The cancelled turn may still forward a late delta to its old collector: ignored.
        s1.send(TurnEvent.TextDelta(" late")); runCurrent()
        assertEquals("one", (vm.cardOf(t1) as AgentCard.Stream).text)
        s2.send(TurnEvent.TextDelta("two")); runCurrent()
        val c2 = vm.cardOf(t2) as AgentCard.Stream
        assertEquals("two", c2.text)
        assertTrue(c2.running)
    }

    @Test fun cancelOnOneCardDoesNotStrandOther() = runTest(dispatcher) {
        settings.setCloudProvider(CloudProvider.CLAUDE)
        val cloudGate = CompletableDeferred<AgentOutcome>()
        router.nextRoute = { input, _, _ ->
            if (input == "capital of peru") {
                AgentOutcome.Answer("Lima (nano)", Source.NANO, canAskCloud = true)
            } else {
                AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
            }
        }
        router.nextCloud = { _, _, _ -> cloudGate.await() }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val vm = vm()
        val t1 = send(vm, "capital of peru")
        val t2 = send(vm, "text mom hi")
        assertTrue(vm.cardOf(t2) is AgentCard.Confirm)

        vm.onAskCloud(t1); runCurrent()
        assertTrue(vm.cardOf(t1) is AgentCard.Working)
        advanceTimeBy(PERMISSION_ARM_MS) // tap guard on standalone cards
        vm.onCancelCard(t2); runCurrent()
        assertEquals(AgentCard.Status("Cancelled"), vm.cardOf(t2))

        cloudGate.complete(AgentOutcome.Answer("Lima (claude)", Source.CLOUD_CLAUDE, canAskCloud = false))
        runCurrent()
        assertEquals("Lima (claude)", (vm.cardOf(t1) as AgentCard.Answer).text)
    }

    @Test fun permissionCardShowsToolAndCommand() = runTest(dispatcher) {
        val script = engine.script("list pdfs")
        val vm = vm()
        val turn = send(vm, "list pdfs")
        script.send(TurnEvent.Permission(shellPermission("fd -e pdf"), PolicyDecision.Ask("prog:fd"))); runCurrent()
        val perm = (vm.cardOf(turn) as AgentCard.Stream).permission!!
        assertEquals("phone_shell", perm.title)
        assertEquals("fd -e pdf", perm.command)
        assertEquals("fd -e pdf", perm.detail)
        assertTrue(perm.detailIsCommand)
        assertEquals("prog:fd", perm.alwaysKey)
        assertEquals("fd", perm.alwaysLabel)
        assertFalse(perm.risky)
        assertNull(perm.answer)
        assertEquals(turn, vm.state.value.actionableTurnId)
    }

    @Test fun allowAlwaysRemembersKey() = runTest(dispatcher) {
        val script = engine.script("list pdfs")
        val vm = vm()
        val turn = send(vm, "list pdfs")
        val req = shellPermission("fd -e pdf")
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:fd"))); runCurrent()
        choose(vm, turn, PermissionChoice.ALWAYS); runCurrent()
        assertEquals(listOf(FakeEngine.Answer(turn, req, "allow-1", "prog:fd")), engine.answers)
        val perm = (vm.cardOf(turn) as AgentCard.Stream).permission!!
        assertNotNull(perm.answer)
        // A second tap does nothing.
        choose(vm, turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(1, engine.answers.size)
    }

    @Test fun allowOnceAndDenyUseMatchingOptions() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        val req1 = shellPermission("ls /sdcard", id = 1)
        val req2 = shellPermission("ls /sdcard/Download", id = 2)
        script.send(TurnEvent.Permission(req1, PolicyDecision.Ask("prog:ls"))); runCurrent()
        choose(vm, turn, PermissionChoice.ONCE); runCurrent()
        script.send(TurnEvent.Permission(req2, PolicyDecision.Ask("prog:ls"))); runCurrent()
        choose(vm, turn, PermissionChoice.DENY); runCurrent()
        assertEquals(
            listOf(
                FakeEngine.Answer(turn, req1, "allow-1", null),
                FakeEngine.Answer(turn, req2, "deny-1", null),
            ),
            engine.answers,
        )
    }

    @Test fun alwaysAskHasNoAlwaysButton() = runTest(dispatcher) {
        val script = engine.script("clean up")
        val vm = vm()
        val turn = send(vm, "clean up")
        val req = shellPermission("rm -rf /sdcard/tmp")
        script.send(TurnEvent.Permission(req, PolicyDecision.AlwaysAsk)); runCurrent()
        val perm = (vm.cardOf(turn) as AgentCard.Stream).permission!!
        assertNull(perm.alwaysKey)
        assertTrue(perm.risky)
        choose(vm, turn, PermissionChoice.ALWAYS); runCurrent()
        assertTrue(engine.answers.isEmpty())
    }

    @Test fun homeWhileHomeKeepsTurnWaitingOnPermission() = runTest(dispatcher) {
        val script = engine.script("list pdfs")
        val vm = vm()
        val turn = send(vm, "list pdfs")
        val req = shellPermission("fd -e pdf")
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:fd"))); runCurrent()
        vm.onHomePressed(alreadyHome = true); runCurrent()
        assertTrue(engine.answers.isEmpty())
        assertTrue(engine.cancels.isEmpty())
        assertNull((vm.cardOf(turn) as AgentCard.Stream).permission!!.answer)
    }

    @Test fun closeThreadButtonAlsoCancelsPendingPermission() = runTest(dispatcher) {
        val script = engine.script("list pdfs")
        val vm = vm()
        val turn = send(vm, "list pdfs")
        val req = shellPermission("fd -e pdf")
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:fd"))); runCurrent()
        vm.closeThread(); runCurrent()
        assertEquals(listOf(FakeEngine.Answer(turn, req, null, null)), engine.answers)
    }

    @Test fun failedRetryReRunsSameInput() = runTest(dispatcher) {
        val script = engine.script("summarise downloads")
        val vm = vm()
        val turn = send(vm, "summarise downloads")
        script.send(TurnEvent.TextDelta("Part")); runCurrent()
        script.send(TurnEvent.Failed("agy stopped unexpectedly", retryable = true)); runCurrent()
        val failed = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("agy stopped unexpectedly", failed.failed?.message)
        assertTrue(failed.failed!!.retryable)
        assertFalse(failed.running)

        engine.script("summarise downloads")
        vm.onRetry(turn); runCurrent()
        assertEquals(listOf(turn to "summarise downloads", turn to "summarise downloads"), engine.runs)
        assertTrue(vm.cardOf(turn) is AgentCard.Working)
    }

    @Test fun failureBeforeAnyOutputStillOffersRetry() = runTest(dispatcher) {
        val script = engine.script("hello")
        val vm = vm()
        val turn = send(vm, "hello")
        script.send(TurnEvent.Failed("Couldn't reach agy: relay not ready", retryable = true)); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("Couldn't reach agy: relay not ready", card.failed?.message)
        assertEquals("hello", card.input)
    }

    @Test fun phoneBrainDownloadFailureCarriesTheSettingsAction() = runTest(dispatcher) {
        val script = engine.script("hello")
        val vm = vm()
        val turn = send(vm, "hello")
        script.send(
            TurnEvent.Failed("Download the phone brain", retryable = false, action = dev.draco.launcher.agent.TurnAction.OPEN_PHONE_BRAIN_SETTINGS),
        ); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(dev.draco.launcher.agent.TurnAction.OPEN_PHONE_BRAIN_SETTINGS, card.failed?.action)
        assertFalse(card.failed!!.retryable)
    }

    @Test fun statusLineShowsOnStreamCard() = runTest(dispatcher) {
        val script = engine.script("hello")
        val vm = vm()
        val turn = send(vm, "hello")
        script.send(TurnEvent.Status("Starting agy…")); runCurrent()
        assertEquals(AgentCard.Working("Starting agy…"), vm.cardOf(turn))
        script.send(TurnEvent.TextDelta("Hi")); runCurrent()
        script.send(TurnEvent.Status("Still working…")); runCurrent()
        assertEquals("Still working…", (vm.cardOf(turn) as AgentCard.Stream).status)
    }

    @Test fun stopButtonCancelsOnlyThatTurn() = runTest(dispatcher) {
        val script = engine.script("long task")
        val vm = vm()
        val turn = send(vm, "long task")
        script.send(TurnEvent.TextDelta("Working on it")); runCurrent()
        vm.onCancelCard(turn); runCurrent()
        assertEquals(listOf(turn), engine.cancels)
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("Stopped", card.status)
        assertFalse(card.running)
    }

    @Test fun brainChipPersists() = runTest(dispatcher) {
        val vm = vm()
        vm.selectBrain(Brain.AGY); runCurrent()
        assertEquals(Brain.AGY, settings.settings.first().brain)
        assertEquals(Brain.AGY, vm.state.value.settings.brain)
        send(vm, "hello")
        assertEquals(Brain.AGY, engine.brains.last())
    }

    @Test fun finishedStreamTextIsHistoryForNextTurn() = runTest(dispatcher) {
        val script = engine.script("first")
        router.nextRoute = { _, _, _ -> AgentOutcome.Answer("ok", Source.NANO, false) }
        val vm = vm()
        send(vm, "first")
        script.send(TurnEvent.TextDelta("streamed reply")); runCurrent()
        script.send(TurnEvent.Done); runCurrent()
        send(vm, "second")
        assertEquals(
            listOf(ChatTurn(true, "first"), ChatTurn(false, "streamed reply")),
            router.routeCalls.last().second,
        )
    }

    @Test fun turnThatFinishesWithoutSuspendingWorksOnImmediateMain() = runTest(dispatcher) {
        // Production Main is immediate: a turn may run to completion inside launch() itself.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("set_timer", mapOf("seconds" to "60"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Set timer", needsConfirm = false) { "Timer set" }) }
        val vm = vm()
        val turn = send(vm, "timer 1 min")
        assertEquals(AgentCard.Done("Timer set"), vm.cardOf(turn))
        val turn2 = send(vm, "timer again")
        assertEquals(AgentCard.Done("Timer set"), vm.cardOf(turn2))
    }

    @Test fun noAllowOnceOptionHidesAllowOnce() = runTest(dispatcher) {
        val script = engine.script("odd agent")
        val vm = vm()
        val turn = send(vm, "odd agent")
        val req = shellPermission("ls /sdcard").copy(
            options = listOf(
                PermissionOption("always-1", "Always", "allow_always"),
                PermissionOption("deny-1", "Deny", "reject_once"),
            ),
        )
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:ls"))); runCurrent()
        val perm = (vm.cardOf(turn) as AgentCard.Stream).permission!!
        assertNull(perm.allowOnceId)
        choose(vm, turn, PermissionChoice.ONCE); runCurrent()
        choose(vm, turn, PermissionChoice.ALWAYS); runCurrent()
        assertTrue(engine.answers.isEmpty())
        choose(vm, turn, PermissionChoice.DENY); runCurrent()
        assertEquals(listOf(FakeEngine.Answer(turn, req, "deny-1", null)), engine.answers)
    }

    // ---- Final review I1: leaving home never kills a running turn ----

    @Test fun openingAnAppMidTurnKeepsTheTurnRunning() = runTest(dispatcher) {
        val script = engine.script("what is the time")
        val vm = vm()
        val turn = send(vm, "what is the time")
        script.send(TurnEvent.TextDelta("It is")); runCurrent()
        vm.openApp(maps); runCurrent()
        assertEquals(listOf(maps), actions.launched)
        assertTrue(engine.cancels.isEmpty())
        script.send(TurnEvent.TextDelta(" 9:00")); runCurrent()
        script.send(TurnEvent.Done); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals("It is 9:00", card.text)
        assertFalse(card.running)
        assertNull(card.status)
    }

    @Test fun homeReturningFromAnotherAppKeepsRunningTurn() = runTest(dispatcher) {
        val script = engine.script("what is the time")
        val vm = vm()
        val turn = send(vm, "what is the time")
        script.send(TurnEvent.TextDelta("It is")); runCurrent()
        vm.onHomePressed(alreadyHome = false); runCurrent()
        assertTrue(engine.cancels.isEmpty())
        script.send(TurnEvent.Done); runCurrent()
        assertEquals("It is", (vm.cardOf(turn) as AgentCard.Stream).text)
    }

    @Test fun homeReturningFromAnotherAppKeepsFinishedThread() = runTest(dispatcher) {
        val script = engine.script("what is the time")
        val vm = vm()
        val turn = send(vm, "what is the time")
        script.send(TurnEvent.TextDelta("9:00")); runCurrent()
        script.send(TurnEvent.Done); runCurrent()
        vm.openDrawer(); runCurrent()
        vm.onHomePressed(alreadyHome = false); runCurrent()
        assertEquals("9:00", (vm.cardOf(turn) as AgentCard.Stream).text)
        assertFalse(vm.state.value.drawerOpen)
    }

    @Test fun homeWhileHomeWithRunningTurnKeepsThreadButResetsUi() = runTest(dispatcher) {
        val script = engine.script("long task")
        val vm = vm()
        val turn = send(vm, "long task")
        script.send(TurnEvent.TextDelta("Working")); runCurrent()
        vm.openComposer(); vm.onQueryChange("draft"); runCurrent()
        vm.onHomePressed(alreadyHome = true); runCurrent()
        assertTrue(engine.cancels.isEmpty())
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).running)
        assertEquals("", vm.state.value.query)
        assertFalse(vm.state.value.composerOpen)
    }

    @Test fun homeWhileHomeWithNoActiveTurnClearsThread() = runTest(dispatcher) {
        val script = engine.script("hello")
        val vm = vm()
        send(vm, "hello")
        script.send(TurnEvent.TextDelta("Hi")); runCurrent()
        script.send(TurnEvent.Done); runCurrent()
        vm.onHomePressed(alreadyHome = true); runCurrent()
        assertTrue(vm.state.value.thread.isEmpty())
    }

    @Test fun openingAnAppWithNoActiveTurnClearsThread() = runTest(dispatcher) {
        val script = engine.script("hello")
        val vm = vm()
        send(vm, "hello")
        script.send(TurnEvent.Done); runCurrent()
        vm.openApp(maps); runCurrent()
        assertTrue(vm.state.value.thread.isEmpty())
    }

    // ---- Final review I2: permission prompts queue ----

    @Test fun secondPermissionQueuesBehindFirst() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        val req1 = shellPermission("ls /sdcard", id = 1)
        val req2 = shellPermission("ls /sdcard/Download", id = 2)
        script.send(TurnEvent.Permission(req1, PolicyDecision.Ask("prog:ls"))); runCurrent()
        script.send(TurnEvent.Permission(req2, PolicyDecision.Ask("prog:ls"))); runCurrent()
        var card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(req1, card.permission!!.req)
        assertEquals(1, card.queuedPermissions)

        choose(vm, turn, PermissionChoice.DENY); runCurrent()
        card = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(req2, card.permission!!.req)
        assertNull(card.permission!!.answer)
        assertEquals(0, card.queuedPermissions)
        assertEquals(turn, vm.state.value.actionableTurnId)

        choose(vm, turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(
            listOf(FakeEngine.Answer(turn, req1, "deny-1", null), FakeEngine.Answer(turn, req2, "allow-1", null)),
            engine.answers,
        )
    }

    @Test fun closeThreadCancelsEveryQueuedPermission() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        val req1 = shellPermission("ls /sdcard", id = 1)
        val req2 = shellPermission("ls /sdcard/Download", id = 2)
        script.send(TurnEvent.Permission(req1, PolicyDecision.Ask("prog:ls"))); runCurrent()
        script.send(TurnEvent.Permission(req2, PolicyDecision.Ask("prog:ls"))); runCurrent()
        vm.closeThread(); runCurrent()
        assertEquals(
            listOf(FakeEngine.Answer(turn, req1, null, null), FakeEngine.Answer(turn, req2, null, null)),
            engine.answers,
        )
        assertTrue(turn in engine.cancels)
    }

    @Test fun stopMarksEveryQueuedPermissionCancelled() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        script.send(TurnEvent.Permission(shellPermission("ls a", id = 1), PolicyDecision.Ask("prog:ls"))); runCurrent()
        script.send(TurnEvent.Permission(shellPermission("ls b", id = 2), PolicyDecision.Ask("prog:ls"))); runCurrent()
        vm.onCancelCard(turn); runCurrent()
        val card = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(card.permissions.all { it.answer == "Cancelled" })
        assertEquals(0, card.queuedPermissions)
    }

    // ---- Final review I3: no instant taps ----

    @Test fun permissionTapsIgnoredUntilArmed() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        val req1 = shellPermission("ls a", id = 1)
        val req2 = shellPermission("ls b", id = 2)
        script.send(TurnEvent.Permission(req1, PolicyDecision.Ask("prog:ls"))); runCurrent()
        val shownAt = (vm.cardOf(turn) as AgentCard.Stream).permission!!.shownAtMs
        assertEquals(testScheduler.currentTime, shownAt)

        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertTrue(engine.answers.isEmpty())

        advanceTimeBy(1)
        vm.onPermissionChoice(turn, PermissionChoice.DENY); runCurrent()
        assertEquals(listOf(FakeEngine.Answer(turn, req1, "deny-1", null)), engine.answers)

        // The next prompt arrives later; its delay starts when it is shown.
        advanceTimeBy(5_000)
        script.send(TurnEvent.Permission(req2, PolicyDecision.Ask("prog:ls"))); runCurrent()
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(1, engine.answers.size)
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(2, engine.answers.size)
    }

    @Test fun queuedPromptArmsWhenItBecomesFront() = runTest(dispatcher) {
        val script = engine.script("two asks")
        val vm = vm()
        val turn = send(vm, "two asks")
        script.send(TurnEvent.Permission(shellPermission("ls a", id = 1), PolicyDecision.Ask("prog:ls"))); runCurrent()
        script.send(TurnEvent.Permission(shellPermission("ls b", id = 2), PolicyDecision.Ask("prog:ls"))); runCurrent()
        advanceTimeBy(10_000)
        vm.onPermissionChoice(turn, PermissionChoice.DENY); runCurrent()
        // The second prompt just replaced the first under the finger: a quick second tap is ignored.
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(1, engine.answers.size)
        assertEquals(testScheduler.currentTime, (vm.cardOf(turn) as AgentCard.Stream).permission!!.shownAtMs)
    }

    @Test fun pendingPermissionFlagDrivesScrollPause() = runTest(dispatcher) {
        val script = engine.script("ask")
        val vm = vm()
        val turn = send(vm, "ask")
        assertFalse(vm.state.value.permissionPending)
        script.send(TurnEvent.Permission(shellPermission("ls a", id = 1), PolicyDecision.Ask("prog:ls"))); runCurrent()
        assertTrue(vm.state.value.permissionPending)
        choose(vm, turn, PermissionChoice.DENY); runCurrent()
        assertFalse(vm.state.value.permissionPending)
    }

    // ---- Stage 2 Phase 2 Task 3: MCP tool requests ----

    @Test fun mcpMessageShowsConfirmCardAndDoesNotRunUntilConfirm() = runTest(dispatcher) {
        val script = engine.script("text mom")
        val vm = vm()
        val turn = send(vm, "text mom")
        val call = ToolCall("message", mapOf("who" to "Mom", "text" to "hi"))
        executor.nextPrepare = { calls ->
            assertEquals(listOf(call), calls)
            listOf(PreparedStep.Ready("Text Mom (+911): hi", needsConfirm = true) { "Texting Mom" })
        }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, call, reply)); runCurrent()

        val stream = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(stream.toolCard is AgentCard.Confirm)
        assertEquals(turn, vm.state.value.actionableTurnId)
        assertTrue(vm.state.value.permissionPending)
        assertTrue(executor.ran.isEmpty())
        assertFalse(reply.isCompleted)

        confirmTool(vm, turn); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
        assertEquals(McpToolResult("Texting Mom", isError = false), reply.await())
        val after = vm.cardOf(turn) as AgentCard.Stream
        assertNull(after.toolCard)
        assertFalse(vm.state.value.permissionPending)
        assertNull(vm.state.value.actionableTurnId)
    }

    @Test fun mcpCallAndDeleteNoteAlwaysRequireConfirmEvenIfStepSaysSafe() = runTest(dispatcher) {
        val script = engine.script("call mom and delete note")
        val vm = vm()
        val turn = send(vm, "call mom and delete note")

        val callReq = ToolCall("call", mapOf("who" to "Mom"))
        val deleteReq = ToolCall("delete_note", mapOf("id" to "1"))
        executor.nextPrepare = { calls ->
            when (calls.single().tool) {
                "call" -> listOf(PreparedStep.Ready("Call Mom", needsConfirm = false) { "Calling Mom" })
                else -> listOf(PreparedStep.Ready("Delete note #1", needsConfirm = false) { "Note deleted" })
            }
        }
        val r1 = CompletableDeferred<McpToolResult>()
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, callReq, r1)); runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)
        assertTrue(executor.ran.isEmpty())

        script.send(TurnEvent.ToolRequest(turn, deleteReq, r2)); runCurrent()
        assertEquals(1, (vm.cardOf(turn) as AgentCard.Stream).queuedTools)

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Calling Mom", isError = false), r1.await())
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)
        assertEquals(0, (vm.cardOf(turn) as AgentCard.Stream).queuedTools)
        assertFalse(r2.isCompleted)

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Note deleted", isError = false), r2.await())
        assertEquals(listOf("Calling Mom", "Note deleted"), executor.ran)
    }

    @Test fun mcpCancelCompletesReplyWithIsErrorAndKeepsTurnRunning() = runTest(dispatcher) {
        val script = engine.script("text mom")
        val vm = vm()
        val turn = send(vm, "text mom")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), reply))
        runCurrent()

        cancelTool(vm, turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertEquals(McpToolResult("User cancelled", isError = true), reply.await())
        val stream = vm.cardOf(turn) as AgentCard.Stream
        assertNull(stream.toolCard)
        assertTrue(stream.running)
        assertTrue(engine.cancels.isEmpty())

        script.send(TurnEvent.TextDelta("Okay, cancelled.")); runCurrent()
        script.send(TurnEvent.Done); runCurrent()
        assertEquals("Okay, cancelled.", (vm.cardOf(turn) as AgentCard.Stream).text)
    }

    @Test fun closeThreadCompletesPendingAndQueuedMcpToolRequestsWithError() = runTest(dispatcher) {
        val script = engine.script("text mom")
        val vm = vm()
        val turn = send(vm, "text mom")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val r1 = CompletableDeferred<McpToolResult>()
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), r1))
        script.send(TurnEvent.ToolRequest(turn, ToolCall("call", mapOf("who" to "Dad")), r2))
        runCurrent()

        vm.closeThread(); runCurrent()
        assertEquals(McpToolResult("User cancelled", isError = true), r1.await())
        assertEquals(McpToolResult("User cancelled", isError = true), r2.await())
        assertTrue(executor.ran.isEmpty())
    }

    @Test fun mcpSafeToolSetTimerRunsWithoutCard() = runTest(dispatcher) {
        val script = engine.script("timer 10 min")
        val vm = vm()
        val turn = send(vm, "timer 10 min")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Set timer for 10 min", needsConfirm = false) { "Timer set for 10 min" }) }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("set_timer", mapOf("seconds" to "600")), reply))
        runCurrent()

        assertEquals(AgentCard.Working("Thinking…"), vm.cardOf(turn))
        assertEquals(listOf("Timer set for 10 min"), executor.ran)
        assertEquals(McpToolResult("Timer set for 10 min", isError = false), reply.await())
    }

    @Test fun mcpChooseContactLeadsToConfirmForCall() = runTest(dispatcher) {
        val script = engine.script("call mom")
        val vm = vm()
        val turn = send(vm, "call mom")
        val call = ToolCall("call", mapOf("who" to "Mom"))
        val momHome = ContactOption("Mom", "555-0100", "Home")
        val momWork = ContactOption("Mom", "555-0199", "Work")
        executor.nextPrepare = { listOf(PreparedStep.ChooseContact(call, listOf(momHome, momWork))) }
        executor.nextChosen = { _, opt -> PreparedStep.Ready("Call ${opt.name} (${opt.number})", needsConfirm = false) { "Calling ${opt.name}" } }

        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, call, reply)); runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.ChooseContact)

        pickToolContact(vm, turn, momWork); runCurrent()
        val confirm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm
        assertEquals(listOf("Call Mom (555-0199)"), confirm.lines)
        assertTrue(executor.ran.isEmpty())
        assertFalse(reply.isCompleted)

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Calling Mom", isError = false), reply.await())
        assertEquals(listOf("Calling Mom"), executor.ran)
    }

    @Test fun mcpNeedsPermissionAndUnavailableHandled() = runTest(dispatcher) {
        val script = engine.script("call mom")
        val vm = vm()
        val turn = send(vm, "call mom")
        val call = ToolCall("call", mapOf("who" to "Mom"))
        var granted = false
        executor.nextPrepare = {
            if (!granted) listOf(PreparedStep.Unavailable("Allow contacts access to find people", Manifest.permission.READ_CONTACTS))
            else listOf(PreparedStep.Ready("Call Mom", needsConfirm = false) { "Calling Mom" })
        }
        val r1 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, call, r1)); runCurrent()
        val permCard = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.NeedsPermission
        assertEquals(Manifest.permission.READ_CONTACTS, permCard.permission)

        granted = true
        vm.onPermissionResult(turn, granted = true); runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)
        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Calling Mom", isError = false), r1.await())

        executor.nextPrepare = { listOf(PreparedStep.Unavailable("No contact called Nobody")) }
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("call", mapOf("who" to "Nobody")), r2)); runCurrent()
        assertEquals(McpToolResult("No contact called Nobody", isError = true), r2.await())
        assertNull((vm.cardOf(turn) as AgentCard.Stream).toolCard)
    }

    @Test fun mcpToolRequestQueuesBehindPendingPermission() = runTest(dispatcher) {
        val script = engine.script("perm then msg")
        val vm = vm()
        val turn = send(vm, "perm then msg")
        val req = shellPermission("fd -e pdf")
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:fd"))); runCurrent()

        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), reply))
        runCurrent()

        var stream = vm.cardOf(turn) as AgentCard.Stream
        assertNull(stream.toolCard)
        assertEquals(1, stream.queuedTools)
        assertTrue(executor.ran.isEmpty())

        choose(vm, turn, PermissionChoice.ONCE); runCurrent()
        stream = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(stream.toolCard is AgentCard.Confirm)
        assertEquals(0, stream.queuedTools)

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Texting Mom", isError = false), reply.await())
        assertEquals(listOf("Texting Mom"), executor.ran)
    }

    @Test fun toolRequestThenPermissionThenSecondToolRequestArmsPermissionOnTransition() = runTest(dispatcher) {
        val script = engine.script("two tools with permission")
        val vm = vm()
        val turn = send(vm, "two tools with permission")
        executor.nextPrepare = { calls ->
            when (calls.single().tool) {
                "message" -> listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
                else -> listOf(PreparedStep.Ready("Call Dad", needsConfirm = true) { "Calling Dad" })
            }
        }
        val r1 = CompletableDeferred<McpToolResult>()
        val r2 = CompletableDeferred<McpToolResult>()
        val permReq = shellPermission("fd -e pdf", id = 42)

        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), r1))
        runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)

        script.send(TurnEvent.Permission(permReq, PolicyDecision.Ask("prog:fd")))
        script.send(TurnEvent.ToolRequest(turn, ToolCall("call", mapOf("who" to "Dad")), r2))
        runCurrent()

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Texting Mom", isError = false), r1.await())

        // First tool finished: permission is now visible instead of starting tool #2, and its 600 ms guard is armed NOW.
        val streamAfterFirst = vm.cardOf(turn) as AgentCard.Stream
        assertNull(streamAfterFirst.toolCard)
        assertEquals(1, streamAfterFirst.queuedTools)
        assertEquals(turn, vm.state.value.actionableTurnId)
        val perm = streamAfterFirst.permission!!
        assertEquals(permReq, perm.req)
        assertEquals(testScheduler.currentTime, perm.shownAtMs)
        assertTrue(perm.shownAtMs > 0L)
        assertFalse(r2.isCompleted)

        // Guard holds for PERMISSION_ARM_MS after the permission becomes visible.
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertTrue(engine.answers.isEmpty())

        advanceTimeBy(1)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(listOf(FakeEngine.Answer(turn, permReq, "allow-1", null)), engine.answers)

        // Once permission is answered, tool #2 surfaces with its own 600 ms guard.
        val streamSecond = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(streamSecond.toolCard is AgentCard.Confirm)
        assertEquals(0, streamSecond.queuedTools)
        assertEquals(testScheduler.currentTime, streamSecond.toolCardShownAtMs)

        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Calling Dad", isError = false), r2.await())
        assertEquals(listOf("Texting Mom", "Calling Dad"), executor.ran)
    }

    @Test fun streamToolCardsEnforceTapGuardAndCancelPrimaryOnConfirm() = runTest(dispatcher) {
        val script = engine.script("guarded tools")
        val vm = vm()
        val turn = send(vm, "guarded tools")
        val call = ToolCall("call", mapOf("who" to "Mom"))
        val momHome = ContactOption("Mom", "555-0100", "Home")
        val momWork = ContactOption("Mom", "555-0199", "Work")
        var granted = false
        executor.nextPrepare = { calls ->
            when (calls.single().tool) {
                "message" -> listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
                "delete_note" -> listOf(PreparedStep.Ready("Delete note #1", needsConfirm = true) { "Deleted note" })
                "custom_confirm" -> listOf(PreparedStep.Ready("Run custom", needsConfirm = true) { "Ran custom" })
                else -> {
                    if (!granted) listOf(PreparedStep.Unavailable("Allow contacts", Manifest.permission.READ_CONTACTS))
                    else listOf(PreparedStep.ChooseContact(call, listOf(momHome, momWork)))
                }
            }
        }
        executor.nextChosen = { _, opt ->
            PreparedStep.Ready("Call ${opt.name} (${opt.number})", needsConfirm = false) { "Calling ${opt.name}" }
        }

        // 1. NeedsPermission inside Stream: Cancel guarded for 600 ms; OS callback still works immediately.
        val rCall = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, call, rCall)); runCurrent()
        val permCard = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.NeedsPermission
        assertEquals(Manifest.permission.READ_CONTACTS, permCard.permission)
        assertEquals(testScheduler.currentTime, (vm.cardOf(turn) as AgentCard.Stream).toolCardShownAtMs)
        vm.onCancelCard(turn); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onCancelCard(turn); runCurrent()
        assertFalse(rCall.isCompleted)
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.NeedsPermission)

        granted = true
        vm.onPermissionResult(turn, granted = true); runCurrent()

        // 2. ChooseContact inside Stream: pick & cancel guarded for 600 ms.
        val afterGrant = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(afterGrant.toolCard is AgentCard.ChooseContact)
        assertEquals(testScheduler.currentTime, afterGrant.toolCardShownAtMs)
        vm.onPickContact(turn, momHome); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onPickContact(turn, momHome); runCurrent()
        vm.onCancelCard(turn); runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.ChooseContact)

        advanceTimeBy(1)
        vm.onPickContact(turn, momWork); runCurrent()

        // 3. Confirm for call: cancelPrimary = true and fresh 600 ms guard.
        val callConfirmStream = vm.cardOf(turn) as AgentCard.Stream
        val callConfirm = callConfirmStream.toolCard as AgentCard.Confirm
        assertTrue(callConfirm.cancelPrimary)
        assertEquals(testScheduler.currentTime, callConfirmStream.toolCardShownAtMs)
        vm.onConfirm(turn); runCurrent()
        vm.onCancelCard(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertFalse(rCall.isCompleted)
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onConfirm(turn); runCurrent()
        assertEquals(McpToolResult("Calling Mom", isError = false), rCall.await())

        // 4. message & delete_note have cancelPrimary = true; non-risky confirm has cancelPrimary = false.
        val rMsg = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), rMsg))
        runCurrent()
        assertTrue(((vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm).cancelPrimary)
        vm.onCancelCard(turn); runCurrent() // ignored (< 600 ms)
        assertFalse(rMsg.isCompleted)
        cancelTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("User cancelled", isError = true), rMsg.await())

        val rDel = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("delete_note", mapOf("id" to "1")), rDel))
        runCurrent()
        assertTrue(((vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm).cancelPrimary)
        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Deleted note", isError = false), rDel.await())

        val rCustom = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("custom_confirm", emptyMap()), rCustom))
        runCurrent()
        assertFalse(((vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm).cancelPrimary)
        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Ran custom", isError = false), rCustom.await())
    }

    @Test fun secondNeedsPermissionInSameTurnGetsDistinctRequestSeq() = runTest(dispatcher) {
        val unconfined = UnconfinedTestDispatcher(testScheduler)
        Dispatchers.setMain(unconfined)
        val script = engine.script("two permissions in same turn")
        val vm = vm(unconfined)
        val turn = send(vm, "two permissions in same turn")

        var contactsGranted = false
        var callPhoneGranted = false
        executor.nextPrepare = { calls ->
            when (calls.single().tool) {
                "call" -> when {
                    !contactsGranted -> listOf(PreparedStep.Unavailable("Need contacts", Manifest.permission.READ_CONTACTS))
                    !callPhoneGranted -> listOf(PreparedStep.Unavailable("Need phone", Manifest.permission.CALL_PHONE))
                    else -> listOf(PreparedStep.Ready("Call Mom", needsConfirm = true) { "Calling Mom" })
                }
                else -> listOf(PreparedStep.Unavailable("Need contacts again", Manifest.permission.READ_CONTACTS))
            }
        }

        val r1 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("call", mapOf("who" to "Mom")), r1))
        val firstPerm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.NeedsPermission
        assertEquals(Manifest.permission.READ_CONTACTS, firstPerm.permission)
        val firstKey = autoPromptKey(vm.state.value.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == vm.state.value.actionableTurnId } as? ThreadItem.AgentItem)
        assertEquals(Triple(turn, Manifest.permission.READ_CONTACTS, firstPerm.requestSeq), firstKey)

        // Granting READ_CONTACTS synchronously triggers CALL_PHONE in the same turn (StateFlow conflates null).
        contactsGranted = true
        vm.onPermissionResult(turn, granted = true)
        val secondPerm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.NeedsPermission
        assertEquals(Manifest.permission.CALL_PHONE, secondPerm.permission)
        assertTrue(secondPerm.requestSeq > firstPerm.requestSeq)
        val secondKey = autoPromptKey(vm.state.value.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == vm.state.value.actionableTurnId } as? ThreadItem.AgentItem)
        assertEquals(Triple(turn, Manifest.permission.CALL_PHONE, secondPerm.requestSeq), secondKey)
        assertTrue(secondKey != firstKey)

        // Denying CALL_PHONE and starting another tool requesting READ_CONTACTS still increments requestSeq.
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), r2))
        contactsGranted = false
        vm.onPermissionResult(turn, granted = false)
        val thirdPerm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.NeedsPermission
        assertEquals(Manifest.permission.READ_CONTACTS, thirdPerm.permission)
        assertTrue(thirdPerm.requestSeq > secondPerm.requestSeq)
        val thirdKey = autoPromptKey(vm.state.value.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == vm.state.value.actionableTurnId } as? ThreadItem.AgentItem)
        assertEquals(Triple(turn, Manifest.permission.READ_CONTACTS, thirdPerm.requestSeq), thirdKey)
        assertTrue(thirdKey != firstKey && thirdKey != secondKey)
    }

    // ---- Stage 2 Phase 2 Task 4: Images and file cards ----

    @Test fun streamExtractsTextPathsOnDoneAndDeduplicatesMedia() = runTest(dispatcher) {
        val script = engine.script("find files")
        val vm = vm()
        val turn = send(vm, "find files")
        script.send(
            TurnEvent.Media(
                dev.draco.launcher.agent.acp.ContentBlock.ResourceLink(
                    uri = "file:///sdcard/Download/a.pdf",
                    name = "a.pdf",
                    mimeType = "application/pdf",
                    size = 2048L,
                ),
            ),
        )
        script.send(
            TurnEvent.TextDelta(
                "Found /storage/emulated/0/Download/a.pdf and /sdcard/Documents/notes.txt, " +
                    "skipping /sdcard/.hidden/secret.txt and /sdcard/../etc/passwd.",
            ),
        )
        runCurrent()

        val mid = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(listOf("a.pdf"), mid.media.map { it.label })

        script.send(TurnEvent.Done); runCurrent()
        val done = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(listOf("a.pdf", "notes.txt"), done.media.map { it.label })
        val firstFile = done.media[0] as dev.draco.launcher.ui.chat.ChatMedia.File
        assertEquals("2 KB", firstFile.model.sizeLabel)
    }

    @Test fun streamKeepsImageMediaAndFileMediaInOrder() = runTest(dispatcher) {
        val script = engine.script("show screenshot")
        val vm = vm()
        val turn = send(vm, "show screenshot")
        script.send(
            TurnEvent.Media(
                dev.draco.launcher.agent.acp.ContentBlock.Image("image/png", "AAAA"),
            ),
        )
        script.send(TurnEvent.TextDelta("Also saved /sdcard/Pictures/shot.png"))
        script.send(TurnEvent.Done); runCurrent()

        val done = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(2, done.media.size)
        assertTrue(done.media[0] is dev.draco.launcher.ui.chat.ChatMedia.Image)
        assertTrue(done.media[1] is dev.draco.launcher.ui.chat.ChatMedia.File)
        assertEquals("shot.png", done.media[1].label)
    }

    // ---- Stage 2 Phase 2 Task 5: Throttled markdown parsing in Stream card ----

    @Test fun streamMarkdownIsThrottledToAtMost10ReParsesPerSecondAndFinalizedOnDone() = runTest(dispatcher) {
        val script = engine.script("stream md")
        val parseTimesMs = mutableListOf<Long>()
        val parsedInputs = mutableListOf<String>()
        val vm = vm(
            parseMarkdown = { text ->
                parseTimesMs += testScheduler.currentTime
                parsedInputs += text
                Markdown.parse(text)
            },
        )
        val turn = send(vm, "stream md")

        // Leading edge parses immediately at t = 0.
        script.send(TurnEvent.TextDelta("# Title\n")); runCurrent()
        assertEquals(listOf(0L), parseTimesMs)
        assertEquals(MdBlockList(Markdown.parse("# Title\n")), (vm.cardOf(turn) as AgentCard.Stream).blocks)

        // Rapid deltas over 1000 ms (every 10 ms): re-parses happen at most every 100 ms (<= 10 re-parses/s).
        for (i in 1..100) {
            advanceTimeBy(10)
            script.send(TurnEvent.TextDelta("w$i "))
            runCurrent()
        }
        // 1 initial parse at t=0 + 10 re-parses at t=100, 200, ..., 1000.
        assertEquals(11, parseTimesMs.size)
        for (i in 1 until parseTimesMs.size) {
            assertTrue(
                "Expected >= 100ms between parses, got ${parseTimesMs[i] - parseTimesMs[i - 1]}",
                parseTimesMs[i] - parseTimesMs[i - 1] >= HomeViewModel.MARKDOWN_THROTTLE_MS,
            )
        }

        // Delta inside the next 100 ms throttle window is held until Done, which immediately triggers final parse.
        advanceTimeBy(20)
        script.send(TurnEvent.TextDelta("**done**"))
        runCurrent()
        assertEquals(11, parseTimesMs.size)

        advanceTimeBy(10)
        script.send(TurnEvent.Done); runCurrent()
        assertEquals(12, parseTimesMs.size)
        val done = vm.cardOf(turn) as AgentCard.Stream
        assertFalse(done.running)
        assertEquals(MdBlockList(Markdown.parse(done.text)), done.blocks)
        assertEquals(done.text, parsedInputs.last())
    }

    @Test fun streamDoneSkipsDuplicateParseWhenLatestTextAlreadyParsed() = runTest(dispatcher) {
        val script = engine.script("exact md")
        var parseCount = 0
        val vm = vm(
            parseMarkdown = { text ->
                parseCount++
                Markdown.parse(text)
            },
        )
        val turn = send(vm, "exact md")
        script.send(TurnEvent.TextDelta("**exact**")); runCurrent()
        assertEquals(1, parseCount)

        script.send(TurnEvent.Done); runCurrent()
        assertEquals(1, parseCount)
        val done = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(MdBlockList(Markdown.parse("**exact**")), done.blocks)
    }

    @Test fun streamMarkdownParsesOffMainThread() = runTest(dispatcher) {
        val bgExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-md-compute") }
        val bgDispatcher = bgExecutor.asCoroutineDispatcher()
        try {
            val script = engine.script("bg md")
            val parseThreads = mutableListOf<String>()
            val parsedSignal = CompletableDeferred<Unit>()
            val vm = vm(
                computeDispatcher = bgDispatcher,
                parseMarkdown = { text ->
                    parseThreads += Thread.currentThread().name
                    Markdown.parse(text).also {
                        if (text.contains("Done!")) parsedSignal.complete(Unit)
                    }
                },
            )
            val turn = vm.submitVoice("bg md")!!
            runCurrent()
            script.send(TurnEvent.TextDelta("- **Done!**")); runCurrent()
            parsedSignal.await()
            val streamDeadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < streamDeadline) {
                val c = vm.cardOf(turn) as? AgentCard.Stream
                if (c != null && c.blocks.items.isNotEmpty()) break
                Thread.sleep(5)
                runCurrent()
            }
            val streamingCard = vm.cardOf(turn) as AgentCard.Stream
            assertTrue(streamingCard.running)
            assertEquals(MdBlockList(Markdown.parse("- **Done!**")), streamingCard.blocks)

            script.send(TurnEvent.Done); runCurrent()
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline) {
                val c = vm.state.value.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == turn }
                    ?.let { (it as ThreadItem.AgentItem).card as? AgentCard.Stream }
                if (c != null && !c.running) break
                Thread.sleep(5)
                runCurrent()
            }
            val finalCard = vm.cardOf(turn) as AgentCard.Stream
            assertFalse("Expected turn to finish within 2s", finalCard.running)
            assertTrue(parseThreads.isNotEmpty())
            assertTrue(parseThreads.all { it.startsWith("test-md-compute") })
            assertEquals(MdBlockList(Markdown.parse("- **Done!**")), finalCard.blocks)
            assertEquals("- **Done!**", finalCard.text)
        } finally {
            bgDispatcher.close()
            bgExecutor.shutdownNow()
        }
    }

    @Test fun streamMarkdownThrottledUpdatesPreservePermissionAndToolTapGuards() = runTest(dispatcher) {
        val script = engine.script("guard md")
        val vm = vm()
        val turn = send(vm, "guard md")

        // Start streaming text and leave a throttled update pending.
        script.send(TurnEvent.TextDelta("Checking ")); runCurrent()
        advanceTimeBy(20)
        script.send(TurnEvent.TextDelta("**files**")); runCurrent()

        val req = shellPermission("ls /sdcard", id = 9)
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:ls"))); runCurrent()
        val shownAt = (vm.cardOf(turn) as AgentCard.Stream).permission!!.shownAtMs

        // Let the throttled markdown parse fire while permission is waiting: shownAtMs must NOT reset.
        advanceTimeBy(100)
        runCurrent()
        val stream = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(shownAt, stream.permission!!.shownAtMs)
        assertEquals(MdBlockList(Markdown.parse("Checking **files**")), stream.blocks)

        // Tap guard still arms at shownAt + PERMISSION_ARM_MS.
        advanceTimeBy(PERMISSION_ARM_MS - 101)
        vm.onPermissionChoice(turn, PermissionChoice.DENY); runCurrent()
        assertTrue(engine.answers.isEmpty())

        advanceTimeBy(1)
        vm.onPermissionChoice(turn, PermissionChoice.DENY); runCurrent()
        assertEquals(1, engine.answers.size)

        // Now verify toolCard tap guard survives a throttled markdown update too.
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Send SMS", needsConfirm = true) { "Sent SMS" })
        }
        script.send(TurnEvent.TextDelta(" Preparing ")); runCurrent()
        advanceTimeBy(20)
        script.send(TurnEvent.TextDelta("**tool**")); runCurrent()
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom")), reply)); runCurrent()
        val toolShownAt = (vm.cardOf(turn) as AgentCard.Stream).toolCardShownAtMs
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)

        // Let the throttled markdown parse fire while toolCard is waiting: toolCardShownAtMs must NOT reset.
        advanceTimeBy(100)
        runCurrent()
        val afterToolParse = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(toolShownAt, afterToolParse.toolCardShownAtMs)
        assertEquals(MdBlockList(Markdown.parse("Checking **files** Preparing **tool**")), afterToolParse.blocks)

        // Tool tap guard still arms at toolShownAt + PERMISSION_ARM_MS.
        advanceTimeBy(PERMISSION_ARM_MS - 101)
        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertFalse(reply.isCompleted)

        advanceTimeBy(1)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Sent SMS"), executor.ran)
        assertEquals(McpToolResult("Sent SMS", isError = false), reply.await())
        assertNull((vm.cardOf(turn) as AgentCard.Stream).toolCard)
    }

    @Test fun streamFailedParsesTrailingMarkdownAndStopCancelsPendingParse() = runTest(dispatcher) {
        val scriptFail = engine.script("fail md")
        val vm = vm()
        val tFail = send(vm, "fail md")
        scriptFail.send(TurnEvent.TextDelta("Part 1 ")); runCurrent()
        advanceTimeBy(20)
        scriptFail.send(TurnEvent.TextDelta("**Part 2**")); runCurrent()
        scriptFail.send(TurnEvent.Failed("Lost connection", retryable = true)); runCurrent()

        val failedCard = vm.cardOf(tFail) as AgentCard.Stream
        assertFalse(failedCard.running)
        assertEquals(MdBlockList(Markdown.parse("Part 1 **Part 2**")), failedCard.blocks)

        val scriptStop = engine.script("stop md")
        var stopParseCount = 0
        val vm2 = vm(parseMarkdown = { text -> stopParseCount++; Markdown.parse(text) })
        val tStop = send(vm2, "stop md")
        scriptStop.send(TurnEvent.TextDelta("Alpha ")); runCurrent()
        assertEquals(1, stopParseCount)
        advanceTimeBy(20)
        scriptStop.send(TurnEvent.TextDelta("Beta")); runCurrent()
        vm2.onCancelCard(tStop); runCurrent()
        advanceTimeBy(500)
        runCurrent()
        assertEquals(1, stopParseCount)
        val stoppedCard = vm2.cardOf(tStop) as AgentCard.Stream
        assertFalse(stoppedCard.running)
        assertEquals("Stopped", stoppedCard.status)
        assertEquals("Alpha Beta", stoppedCard.text)
        assertTrue(stoppedCard.blocks.items.isEmpty())

        // Stopping when text is already parsed preserves consistent blocks.
        val scriptStopClean = engine.script("stop clean")
        val tClean = send(vm2, "stop clean")
        scriptStopClean.send(TurnEvent.TextDelta("**Exact**")); runCurrent()
        vm2.onCancelCard(tClean); runCurrent()
        val cleanCard = vm2.cardOf(tClean) as AgentCard.Stream
        assertFalse(cleanCard.running)
        assertEquals("**Exact**", cleanCard.text)
        assertEquals(MdBlockList(Markdown.parse("**Exact**")), cleanCard.blocks)
    }

    @Test fun stream100DeltasInside100MsProduceAtMostTwoCardEmissions() = runTest(dispatcher) {
        val script = engine.script("burst md")
        val vm = vm()
        val turn = send(vm, "burst md")

        val cardEmissions = mutableListOf<AgentCard>()
        val collectJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            var lastCard: AgentCard? = vm.cardOf(turn)
            vm.state.collect { st ->
                val current = st.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == turn }
                    ?.let { (it as ThreadItem.AgentItem).card }
                if (current != null && current != lastCard) {
                    lastCard = current
                    cardEmissions += current
                }
            }
        }

        // Send 100 deltas inside 100 ms (t = 0..99 ms).
        val expected = StringBuilder()
        for (i in 0 until 100) {
            if (i > 0) advanceTimeBy(1)
            val chunk = "d$i "
            expected.append(chunk)
            script.send(TurnEvent.TextDelta(chunk))
            runCurrent()
        }
        assertTrue("Expected <= 1 card emission inside <100ms, got ${cardEmissions.size}", cardEmissions.size <= 1)

        // Advance to t = 100 ms: trailing throttled publish emits text + blocks together.
        advanceTimeBy(1)
        runCurrent()
        assertTrue("Expected <= 2 card emissions over 100ms, got ${cardEmissions.size}", cardEmissions.size <= 2)
        val streamed = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(expected.toString(), streamed.text)
        assertEquals(MdBlockList(Markdown.parse(expected.toString())), streamed.blocks)

        script.send(TurnEvent.Done); runCurrent()
        assertFalse((vm.cardOf(turn) as AgentCard.Stream).running)
        collectJob.cancel()
    }

    @Test fun confirmedToolCardDropsWithoutRunningWhenReplyAlreadyCompleted() = runTest(dispatcher) {
        val script = engine.script("completed reply confirm")
        val vm = vm()
        val turn = send(vm, "completed reply confirm")
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
        }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), reply))
        runCurrent()
        assertTrue((vm.cardOf(turn) as AgentCard.Stream).toolCard is AgentCard.Confirm)

        advanceTimeBy(PERMISSION_ARM_MS)
        // External completion (e.g. 25s timeout) happens before user tap is dispatched.
        reply.complete(McpToolResult("Timed out waiting for the user", isError = true))
        vm.onConfirm(turn)
        runCurrent()

        assertTrue(executor.ran.isEmpty())
        assertNull((vm.cardOf(turn) as AgentCard.Stream).toolCard)
        assertNull(vm.state.value.actionableTurnId)
    }

    @Test fun externalReplyCompletionRemovesToolCardAndAdvancesQueue() = runTest(dispatcher) {
        val script = engine.script("external completion")
        val vm = vm()
        val turn = send(vm, "external completion")
        executor.nextPrepare = { calls ->
            when (calls.single().tool) {
                "message" -> listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
                else -> listOf(PreparedStep.Ready("Call Dad", needsConfirm = true) { "Calling Dad" })
            }
        }
        val r1 = CompletableDeferred<McpToolResult>()
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), r1))
        script.send(TurnEvent.ToolRequest(turn, ToolCall("call", mapOf("who" to "Dad")), r2))
        runCurrent()

        val firstStream = vm.cardOf(turn) as AgentCard.Stream
        assertTrue(firstStream.toolCard is AgentCard.Confirm)
        assertEquals(1, firstStream.queuedTools)

        // r1 completes externally (timeout / cancelled elsewhere): card drops and r2 advances automatically.
        r1.complete(McpToolResult("Timed out waiting for the user", isError = true))
        runCurrent()

        val secondStream = vm.cardOf(turn) as AgentCard.Stream
        val secondConfirm = secondStream.toolCard as? AgentCard.Confirm
        assertNotNull(secondConfirm)
        assertEquals(listOf("Call Dad"), secondConfirm!!.lines)
        assertEquals(0, secondStream.queuedTools)

        // r2 completes externally: toolCard clears completely.
        r2.complete(McpToolResult("Timed out waiting for the user", isError = true))
        runCurrent()
        assertNull((vm.cardOf(turn) as AgentCard.Stream).toolCard)
        assertNull(vm.state.value.actionableTurnId)
    }

    @Test fun safeToolDoesNotSignalAwaitingApprovalWhileConfirmCardDoesUntilTapped() = runTest(dispatcher) {
        val script = engine.script("safe vs confirm awaiting")
        val vm = vm()
        val turn = send(vm, "safe vs confirm awaiting")

        // Safe tool (needsConfirm = false, e.g. list_notes) never sets awaitingApproval.
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Show notes", needsConfirm = false) { "Notes: none" })
        }
        val rSafe = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("list_notes", emptyMap()), rSafe))
        runCurrent()
        assertEquals(McpToolResult("Notes: none", isError = false), rSafe.await())
        assertTrue(engine.toolAwaitingEvents.none { it.second })

        // Confirm tool signals awaiting = true when card appears, and false as soon as tapped.
        val execGate = CompletableDeferred<Unit>()
        executor.nextPrepare = {
            listOf(
                PreparedStep.Ready("Text Mom: hi", needsConfirm = true) {
                    execGate.await()
                    "Texting Mom"
                },
            )
        }
        val rConfirm = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), rConfirm))
        runCurrent()
        assertEquals(listOf(turn to true), engine.toolAwaitingEvents)

        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onConfirm(turn)
        runCurrent()
        // Card dismissed & awaiting cleared immediately even while execution is still running.
        assertFalse(rConfirm.isCompleted)
        assertEquals(listOf(turn to true, turn to false), engine.toolAwaitingEvents)

        execGate.complete(Unit)
        runCurrent()
        assertEquals(McpToolResult("Texting Mom", isError = false), rConfirm.await())
    }

    @Test fun onResumedRestampsPermissionAndToolCardTapGuards() = runTest(dispatcher) {
        val script = engine.script("resume guard")
        val vm = vm()
        val turn = send(vm, "resume guard")

        // 1. Permission prompt arms after PERMISSION_ARM_MS, then onResumed() re-stamps it.
        val req = shellPermission("ls /sdcard", id = 51)
        script.send(TurnEvent.Permission(req, PolicyDecision.Ask("prog:ls")))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onResumed()
        runCurrent()
        val permAfterResume = (vm.cardOf(turn) as AgentCard.Stream).permission!!
        assertEquals(testScheduler.currentTime, permAfterResume.shownAtMs)

        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertTrue(engine.answers.isEmpty())
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertTrue(engine.answers.isEmpty())
        advanceTimeBy(1)
        vm.onPermissionChoice(turn, PermissionChoice.ONCE); runCurrent()
        assertEquals(1, engine.answers.size)

        // 2. Visible tool card arms after PERMISSION_ARM_MS, then onResumed() re-stamps it.
        executor.nextPrepare = {
            listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" })
        }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("message", mapOf("who" to "Mom", "text" to "hi")), reply))
        runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onResumed()
        runCurrent()
        val streamAfterResume = vm.cardOf(turn) as AgentCard.Stream
        assertEquals(testScheduler.currentTime, streamAfterResume.toolCardShownAtMs)

        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        advanceTimeBy(1)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
        assertEquals(McpToolResult("Texting Mom", isError = false), reply.await())
    }

    // ---- Phone brain Task 4: confirm cards from the phone brain and standalone cards are tap-guarded ----

    @Test fun phoneBrainToggleRequestIsCancelPrimaryConfirmEvenIfExecutorSaysNoConfirm() = runTest(dispatcher) {
        val script = engine.script("turn off wifi")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Turn Wi-Fi off", needsConfirm = false) { "Wi-Fi off" }) }
        val vm = vm()
        val turn = send(vm, "turn off wifi")
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("toggle", mapOf("setting" to "wifi", "state" to "off")), reply))
        runCurrent()
        val confirm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm
        assertTrue(confirm.cancelPrimary)
        vm.onConfirm(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertFalse(reply.isCompleted)
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Wi-Fi off"), executor.ran)
        assertEquals(McpToolResult("Wi-Fi off", isError = false), reply.await())
    }

    @Test fun phoneBrainRequireConfirmShowsACardEvenForAHarmlessTool() = runTest(dispatcher) {
        val script = engine.script("read my file")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Search the web for secret", needsConfirm = false) { "Searching" }) }
        val vm = vm()
        val turn = send(vm, "read my file")
        val reply = CompletableDeferred<McpToolResult>()
        val accepted = CompletableDeferred<Unit>()
        script.send(
            TurnEvent.ToolRequest(turn, ToolCall("web_search", mapOf("query" to "secret")), reply, requireConfirm = true, accepted = accepted),
        )
        runCurrent()
        val confirm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm
        assertTrue(confirm.cancelPrimary)
        assertTrue(executor.ran.isEmpty())
        vm.onConfirm(turn); runCurrent() // inside the 600 ms guard
        assertTrue(executor.ran.isEmpty())
        assertFalse(accepted.isCompleted)
        confirmTool(vm, turn); runCurrent()
        assertTrue("the brain stops its timeout once the tap is accepted", accepted.isCompleted)
        assertEquals(listOf("Searching"), executor.ran)
        assertEquals(McpToolResult("Searching", isError = false), reply.await())
    }

    @Test fun phoneBrainHarmlessToolWithoutRequireConfirmRunsSilently() = runTest(dispatcher) {
        val script = engine.script("alarm at 7")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Set alarm 07:00", needsConfirm = false) { "Alarm set" }) }
        val vm = vm()
        val turn = send(vm, "alarm at 7")
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("set_alarm", mapOf("time" to "07:00")), reply))
        runCurrent()
        assertEquals(listOf("Alarm set"), executor.ran)
        assertEquals(McpToolResult("Alarm set", isError = false), reply.await())
    }

    @Test fun standaloneNeedsPermissionCancelIgnoredUntilArmed() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Unavailable("Allow contacts", "android.permission.READ_CONTACTS")) }
        val vm = vm()
        val turn = send(vm, "text mom hi")
        assertTrue(vm.cardOf(turn) is AgentCard.NeedsPermission)
        vm.onCancelCard(turn); runCurrent()
        assertTrue(vm.cardOf(turn) is AgentCard.NeedsPermission)
        advanceTimeBy(PERMISSION_ARM_MS)
        vm.onCancelCard(turn); runCurrent()
        assertFalse(vm.cardOf(turn) is AgentCard.NeedsPermission)
    }

    @Test fun standaloneConfirmTapsIgnoredUntilArmed() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("message", mapOf("who" to "mom", "text" to "hi"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Text Mom: hi", needsConfirm = true) { "Texting Mom" }) }
        val vm = vm()
        val turn = send(vm, "text mom hi")
        assertTrue(vm.cardOf(turn) is AgentCard.Confirm)
        vm.onConfirm(turn); runCurrent()
        advanceTimeBy(PERMISSION_ARM_MS - 1)
        vm.onConfirm(turn); runCurrent()
        vm.onCancelCard(turn); runCurrent()
        assertTrue(executor.ran.isEmpty())
        assertTrue(vm.cardOf(turn) is AgentCard.Confirm)
        advanceTimeBy(1)
        vm.onConfirm(turn); runCurrent()
        assertEquals(listOf("Texting Mom"), executor.ran)
    }

    // --- Draco-native phone tools ---

    @Test fun toggleFromAgentIsCancelPrimaryConfirm() = runTest(dispatcher) {
        val script = engine.script("wifi off")
        val vm = vm()
        val turn = send(vm, "wifi off")
        executor.nextPrepare = { listOf(PreparedStep.Ready("Turn Wi-Fi off", needsConfirm = true) { "Wi-Fi off" }) }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("toggle", mapOf("setting" to "wifi", "on" to "false")), reply))
        runCurrent()
        val confirm = (vm.cardOf(turn) as AgentCard.Stream).toolCard as AgentCard.Confirm
        assertTrue(confirm.cancelPrimary)
        vm.onConfirm(turn); runCurrent() // inside the 600 ms guard: ignored
        assertTrue(executor.ran.isEmpty())
        confirmTool(vm, turn); runCurrent()
        assertEquals(McpToolResult("Wi-Fi off", isError = false), reply.await())
    }

    @Test fun localToggleConfirmIsCancelPrimary() = runTest(dispatcher) {
        router.nextRoute = { _, _, _ ->
            AgentOutcome.Actions(listOf(ToolCall("toggle", mapOf("setting" to "wifi", "on" to "false"))), Source.LOCAL)
        }
        executor.nextPrepare = { listOf(PreparedStep.Ready("Turn Wi-Fi off", needsConfirm = true) { "Wi-Fi off" }) }
        val vm = vm()
        vm.onQueryChange("wifi off"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue((vm.state.value.card as AgentCard.Confirm).cancelPrimary)
        assertTrue(executor.ran.isEmpty())
    }

    @Test fun findFilesResultBecomesFileCards() = runTest(dispatcher) {
        val script = engine.script("find pdf")
        val vm = vm()
        val turn = send(vm, "find pdf")
        val found = "Found 1 file:\n• a.pdf — /storage/emulated/0/Download/a.pdf (2 KB)"
        executor.nextPrepare = { listOf(PreparedStep.Ready("Find files", needsConfirm = false) { found }) }
        val reply = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("find_files", mapOf("query" to "a")), reply))
        runCurrent()
        assertEquals(McpToolResult(found, isError = false), reply.await())
        val media = (vm.cardOf(turn) as AgentCard.Stream).media
        assertEquals(listOf("/storage/emulated/0/Download/a.pdf"), media.map { (it as ChatMedia.File).model.path })
    }

    @Test fun fileCardsSkipAndroidPathsAndNonFindTools() = runTest(dispatcher) {
        val script = engine.script("find")
        val vm = vm()
        val turn = send(vm, "find")
        val found = "Found 2 files:\n• a.pdf — /storage/emulated/0/Android/data/x/a.pdf\n• b.pdf — /storage/emulated/0/Download/b.pdf"
        executor.nextPrepare = { listOf(PreparedStep.Ready("Find files", needsConfirm = false) { found }) }
        val r1 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("find_files", mapOf("query" to "pdf")), r1))
        runCurrent()
        r1.await()
        assertEquals(
            listOf("/storage/emulated/0/Download/b.pdf"),
            (vm.cardOf(turn) as AgentCard.Stream).media.map { (it as ChatMedia.File).model.path },
        )

        val text = "see /storage/emulated/0/Documents/c.pdf"
        executor.nextPrepare = { listOf(PreparedStep.Ready("Read file", needsConfirm = false) { text }) }
        val r2 = CompletableDeferred<McpToolResult>()
        script.send(TurnEvent.ToolRequest(turn, ToolCall("read_file", mapOf("path" to "/storage/emulated/0/Download/b.txt")), r2))
        runCurrent()
        r2.await()
        assertEquals(1, (vm.cardOf(turn) as AgentCard.Stream).media.size)
    }

    @Test fun specialPermissionsAreNeverAutoPrompted() = runTest(dispatcher) {
        for (perm in listOf(SHIZUKU_PERMISSION, Manifest.permission.MANAGE_EXTERNAL_STORAGE)) {
            val item = ThreadItem.AgentItem(1L, AgentCard.NeedsPermission(perm, "msg", "in", requestSeq = 1L))
            assertNull(autoPromptKey(item))
        }
        val contacts = ThreadItem.AgentItem(1L, AgentCard.NeedsPermission(Manifest.permission.READ_CONTACTS, "m", "in", 1L))
        assertNotNull(autoPromptKey(contacts))
    }
}
