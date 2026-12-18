package com.prajanova.agent.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import com.prajanova.agent.agent.AgentOutcome
import com.prajanova.agent.agent.ChatTurn
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.TurnEngine
import com.prajanova.agent.agent.TurnEvent
import com.prajanova.agent.agent.exec.ContactOption
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.StepExecutor
import com.prajanova.agent.apps.AppActions
import com.prajanova.agent.apps.AppCategory
import com.prajanova.agent.apps.AppEntry
import com.prajanova.agent.apps.AppRepository
import com.prajanova.agent.apps.FakeAppSource
import com.prajanova.agent.apps.LaunchStats
import com.prajanova.agent.apps.appEntryOf
import com.prajanova.agent.settings.SettingsRepository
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

@OptIn(ExperimentalCoroutinesApi::class)
class HomeViewModelTest {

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
            emit(TurnEvent.LocalOutcome(router.route(input)))
            emit(TurnEvent.Done)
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
    private val insta = app("Insta")
    private val spotify = app("Spotify")
    private val maps = app("Maps")
    private lateinit var src: FakeAppSource
    private lateinit var settings: SettingsRepository
    private lateinit var prefs: InMemoryPrefs
    private lateinit var actions: FakeActions
    private lateinit var stats: LaunchStats
    private lateinit var router: StubRouter

    private fun app(label: String) = appEntryOf(label, "pkg.${label.lowercase()}", "Main", 0L, false)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        src = FakeAppSource(listOf(insta, spotify, maps))
        prefs = InMemoryPrefs()
        settings = SettingsRepository(prefs)
        actions = FakeActions()
        stats = LaunchStats(InMemoryPrefs())
        router = StubRouter()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private val phoneBrainMissing = MutableStateFlow(false)
    private val engine by lazy { StubEngine(router) }

    private var defaultModelUses = 0
    private var useDefaultModelImpl: suspend () -> Unit = { defaultModelUses++ }

    private fun TestScope.vm(): HomeViewModel {
        val repo = AppRepository(src, backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(
            repo, settings, actions, stats,
            StubExecutor(),
            engine = engine,
            compute = dispatcher,
            phoneBrainMissing = phoneBrainMissing,
            useDefaultModel = { useDefaultModelImpl() },
        )
        runCurrent()
        return vm
    }

    @Test fun favoritesResolvedAndMissingDropped() = runTest(dispatcher) {
        settings.addFavorite(spotify.id)
        settings.addFavorite("gone/Main#0")
        val vm = vm()
        assertEquals(listOf(spotify.id), vm.state.value.favorites.map { it.id })
    }

    @Test fun favoritesKeepSettingsOrder() = runTest(dispatcher) {
        settings.addFavorite(spotify.id)
        settings.addFavorite(insta.id)
        val vm = vm()
        assertEquals(listOf(spotify, insta), vm.state.value.favorites)
    }

    @Test fun hiddenExcludedFromListButSearchable() = runTest(dispatcher) {
        val vm = vm()
        vm.toggleHidden(insta); runCurrent()
        assertFalse(insta in vm.state.value.listApps)
        assertEquals(setOf(insta.id), vm.state.value.settings.hidden)
        vm.onQueryChange("ins"); runCurrent()
        assertEquals("ins", vm.state.value.query)
        assertTrue(vm.state.value.matches.any { it.app == insta })
        vm.toggleHidden(insta); runCurrent()
        assertTrue(insta in vm.state.value.listApps)
    }

    @Test fun singleMatchSubmitOpensApp() = runTest(dispatcher) {
        val vm = vm()
        vm.openDrawer()
        vm.onQueryChange("spoti"); runCurrent()
        assertEquals(1, vm.state.value.matches.size)
        vm.onSubmit(); runCurrent()
        assertEquals(listOf(spotify), actions.launched)
        assertEquals("", vm.state.value.query)
        assertFalse(vm.state.value.drawerOpen)
    }

    @Test fun drawerSubmitWithSeveralMatchesOpensTopMatch() = runTest(dispatcher) {
        val vm = vm()
        vm.openDrawer()
        vm.onQueryChange("s"); runCurrent()   // Spotify, Insta, Maps all contain "s"
        val top = vm.state.value.matches.first().app
        vm.onSubmit(); runCurrent()
        assertEquals(listOf(top), actions.launched)
        assertFalse(vm.state.value.drawerOpen)
    }

    @Test fun homePressResets() = runTest(dispatcher) {
        val vm = vm()
        vm.openDrawer()
        vm.onQueryChange("x"); runCurrent()
        assertTrue(vm.state.value.drawerOpen)
        val resets = vm.inputResets.value
        vm.onHomePressed(); runCurrent()
        assertFalse(vm.state.value.drawerOpen)
        assertEquals("", vm.state.value.query)
        assertNull(vm.state.value.card)
        assertTrue(vm.inputResets.value > resets)
    }

    @Test fun openAppLaunchesAndResets() = runTest(dispatcher) {
        val vm = vm()
        vm.openDrawer(); vm.onQueryChange("ma"); runCurrent()
        vm.openApp(maps); runCurrent()
        assertEquals(listOf(maps), actions.launched)
        assertFalse(vm.state.value.drawerOpen)
        assertEquals("", vm.state.value.query)
    }

    @Test fun uninstalledFavoriteDisappears() = runTest(dispatcher) {
        settings.addFavorite(spotify.id)
        val vm = vm()
        assertEquals(listOf(spotify), vm.state.value.favorites)
        src.list = listOf(insta, maps)
        src.fire()
        advanceTimeBy(301); runCurrent()
        assertTrue(vm.state.value.favorites.isEmpty())
    }

    @Test fun toggleFavoriteAddsAndRemoves() = runTest(dispatcher) {
        val vm = vm()
        vm.toggleFavorite(maps); runCurrent()
        assertEquals(listOf(maps), vm.state.value.favorites)
        vm.toggleFavorite(maps); runCurrent()
        assertTrue(vm.state.value.favorites.isEmpty())
    }

    @Test fun toggleFavoriteAtFiveIsNoOp() = runTest(dispatcher) {
        repeat(5) { settings.addFavorite("x$it/Main#0") }
        val vm = vm()
        vm.toggleFavorite(maps); runCurrent()
        assertEquals(5, settings.settings.first().favorites.size)
        assertFalse(maps.id in settings.settings.first().favorites)
    }

    @Test fun listAppsSortedAndQueryBlankHasNoMatches() = runTest(dispatcher) {
        val vm = vm()
        assertEquals(listOf("Insta", "Maps", "Spotify"), vm.state.value.listApps.map { it.label })
        assertTrue(vm.state.value.matches.isEmpty())
    }

    private fun cat(label: String, c: AppCategory, work: Boolean = false) =
        appEntryOf(label, "pkg.${label.lowercase()}", "Main", if (work) 10L else 0L, work, c)

    @Test fun chipsOnlyForNonEmptyCategories() = runTest(dispatcher) {
        src.list = listOf(cat("Chat", AppCategory.SOCIAL), cat("Calc", AppCategory.OTHER))
        val vm = vm()
        assertEquals(listOf(DrawerChip.All, DrawerChip.Category(AppCategory.SOCIAL)), vm.state.value.chips)
        assertEquals(DrawerChip.All, vm.state.value.selectedChip)
    }

    @Test fun workChipOnlyWithWorkApps() = runTest(dispatcher) {
        src.list = listOf(cat("Chat", AppCategory.SOCIAL), cat("Mail", AppCategory.PRODUCTIVITY, work = true))
        val vm = vm()
        assertEquals(
            listOf(DrawerChip.All, DrawerChip.Work, DrawerChip.Category(AppCategory.SOCIAL), DrawerChip.Category(AppCategory.PRODUCTIVITY)),
            vm.state.value.chips,
        )
        vm.selectChip(DrawerChip.Work); runCurrent()
        assertEquals(listOf("Mail"), vm.state.value.gridApps.map { it.label })
    }

    @Test fun selectChipFiltersGrid() = runTest(dispatcher) {
        val zed = cat("Zed", AppCategory.SOCIAL)
        val chat = cat("Chat", AppCategory.SOCIAL)
        val secret = cat("Secret", AppCategory.SOCIAL)
        src.list = listOf(zed, cat("Calc", AppCategory.OTHER), secret, chat)
        settings.setHidden(secret.id, true)
        val vm = vm()
        assertEquals(listOf("Calc", "Chat", "Zed"), vm.state.value.gridApps.map { it.label })
        vm.selectChip(DrawerChip.Category(AppCategory.SOCIAL)); runCurrent()
        assertEquals(DrawerChip.Category(AppCategory.SOCIAL), vm.state.value.selectedChip)
        assertEquals(listOf("Chat", "Zed"), vm.state.value.gridApps.map { it.label })
        assertTrue(vm.state.value.gridApps.all { it.category == AppCategory.SOCIAL })
    }

    @Test fun selectedChipFallsBackToAllWhenCategoryEmpties() = runTest(dispatcher) {
        src.list = listOf(cat("Chat", AppCategory.SOCIAL), cat("Calc", AppCategory.OTHER))
        val vm = vm()
        vm.selectChip(DrawerChip.Category(AppCategory.SOCIAL)); runCurrent()
        src.list = listOf(cat("Calc", AppCategory.OTHER))
        src.fire(); advanceTimeBy(301); runCurrent()
        assertEquals(DrawerChip.All, vm.state.value.selectedChip)
        assertEquals(listOf("Calc"), vm.state.value.gridApps.map { it.label })
    }

    @Test fun openAppRecordsLaunch() = runTest(dispatcher) {
        val vm = vm()
        vm.openApp(maps); runCurrent()
        assertTrue(maps.id in stats.recent.first())
        assertEquals(listOf(maps), vm.state.value.recent)
    }

    @Test fun recentSkipsHiddenAndUninstalled() = runTest(dispatcher) {
        stats.record(spotify.id); stats.record("gone/Main#0"); stats.record(insta.id)
        settings.setHidden(insta.id, true)
        val vm = vm()
        assertEquals(listOf(spotify), vm.state.value.recent)
    }

    @Test fun menuShownAndClearedOnHome() = runTest(dispatcher) {
        val vm = vm()
        vm.showMenu(maps); runCurrent()
        assertEquals(maps, vm.state.value.menuFor)
        vm.onHomePressed(); runCurrent()
        assertNull(vm.state.value.menuFor)
        vm.showMenu(maps); vm.dismissMenu(); runCurrent()
        assertNull(vm.state.value.menuFor)
    }

    @Test fun homeResetsChip() = runTest(dispatcher) {
        src.list = listOf(cat("Chat", AppCategory.SOCIAL))
        val vm = vm()
        vm.selectChip(DrawerChip.Category(AppCategory.SOCIAL)); runCurrent()
        vm.onHomePressed(); runCurrent()
        assertEquals(DrawerChip.All, vm.state.value.selectedChip)
    }

    @Test fun openComposerDoesNotOpenDrawer() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); runCurrent()
        assertTrue(vm.state.value.composerOpen)
        assertFalse(vm.state.value.drawerOpen)
    }

    @Test fun typingInComposerFillsMatches() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer()
        vm.onQueryChange("spo"); runCurrent()
        assertTrue(vm.state.value.composerOpen)
        assertEquals(listOf(spotify), vm.state.value.matches.map { it.app })
    }

    @Test fun closeComposerKeepsHomeAndDrawerClosed() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spo"); runCurrent()
        vm.closeComposer(); runCurrent()
        assertFalse(vm.state.value.composerOpen)
        assertFalse(vm.state.value.drawerOpen)
    }

    @Test fun homePressClosesComposerAndClearsQuery() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spo"); runCurrent()
        val resets = vm.inputResets.value
        vm.onHomePressed(); runCurrent()
        assertFalse(vm.state.value.composerOpen)
        assertEquals("", vm.state.value.query)
        assertTrue(vm.inputResets.value > resets)
    }

    @Test fun openDrawerClosesComposer() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); runCurrent()
        vm.openDrawer(); runCurrent()
        assertTrue(vm.state.value.drawerOpen)
        assertFalse(vm.state.value.composerOpen)
    }

    @Test fun homeSubmitWithSingleAppMatchRoutesToAgentInsteadOfOpeningDirectly() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spoti"); runCurrent()
        vm.onSubmit(); runCurrent()
        assertTrue(actions.launched.isEmpty())
        assertEquals(listOf("spoti"), router.routed)
    }

    @Test fun dockCappedAtFiveForOldInstalls() = runTest(dispatcher) {
        val apps = (1..7).map { app("App$it") }
        src.list = apps
        prefs.updateData { p ->
            p.toMutablePreferences().apply { this[stringPreferencesKey("favorites")] = apps.joinToString("\n") { it.id } }
        }
        val vm = vm()
        assertEquals(apps.take(5), vm.state.value.favorites)
    }

    @Test fun swipeUpDrawerClearsComposerText() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spo"); runCurrent()
        val resets = vm.inputResets.value
        vm.openDrawer(); runCurrent()
        assertTrue(vm.state.value.drawerOpen)
        assertFalse(vm.state.value.composerOpen)
        assertEquals("", vm.state.value.query)
        assertTrue(vm.state.value.matches.isEmpty())
        assertTrue(vm.inputResets.value > resets)
    }

    @Test fun openDrawerFromEmptyHomeDoesNotBumpResets() = runTest(dispatcher) {
        val vm = vm()
        val resets = vm.inputResets.value
        vm.openDrawer(); runCurrent()
        assertEquals(resets, vm.inputResets.value)
    }

    @Test fun menuKeepsComposerUnderneath() = runTest(dispatcher) {
        val vm = vm()
        vm.openComposer(); vm.onQueryChange("spo"); runCurrent()
        vm.showMenu(spotify); runCurrent()
        vm.dismissMenu(); runCurrent()
        assertTrue(vm.state.value.composerOpen)
        assertEquals("spo", vm.state.value.query)
    }

    @Test fun downloadCardActionOpensThePhoneBrainSettings() = runTest(dispatcher) {
        val vm = vm()
        var opened = 0
        backgroundScope.launch { vm.openPhoneBrainSettings.collect { opened++ } }
        runCurrent()

        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.OPEN_PHONE_BRAIN_SETTINGS); runCurrent()
        assertEquals(1, opened)

        vm.onOpenPhoneBrainSettings(); runCurrent()
        assertEquals(2, opened)
    }

    @Test fun failedSwitchToQwenDoesNotCrash() = runTest(dispatcher) {
        useDefaultModelImpl = { throw java.io.IOException("disk full") }
        val vm = vm()
        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL); runCurrent()
    }

    @Test fun useDefaultModelButtonSwitchesToQwen() = runTest(dispatcher) {
        val vm = vm()
        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL); runCurrent()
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
                            action = com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL,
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
        val repo = AppRepository(src, backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(
            repo, settings, actions, stats,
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
        assertEquals(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL, failedCard.failed?.action)
        assertEquals(1, runs)

        // Start switch, then tap Retry while switch is still in progress.
        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL); runCurrent()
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
                        action = com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL,
                    ),
                )
            }
            override suspend fun cancel(turnId: Long) = Unit
        }
        val switchGate = CompletableDeferred<Unit>()
        val repo = AppRepository(src, backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(
            repo, settings, actions, stats,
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
        assertEquals(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL, before.failed?.action)

        vm.onFailureAction(com.prajanova.agent.agent.TurnAction.USE_DEFAULT_MODEL); runCurrent()
        switchGate.complete(Unit); runCurrent()

        val after = (vm.state.value.thread.last() as ThreadItem.AgentItem).card as AgentCard.Stream
        assertNull(after.failed?.action)
        assertTrue(after.failed!!.retryable)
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
        val repo = AppRepository(src, backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(
            repo, settings, actions, stats,
            StubExecutor(),
            engine = StubEngine(router),
            compute = dispatcher,
            phoneBrainMissing = flow {
                gate.await()
                emit(true)
            },
        )
        runCurrent()

        assertEquals(3, vm.state.value.listApps.size)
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
}
