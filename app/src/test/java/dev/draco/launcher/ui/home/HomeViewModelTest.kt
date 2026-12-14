package dev.draco.launcher.ui.home

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.FakeAppSource
import dev.draco.launcher.apps.appEntryOf
import dev.draco.launcher.settings.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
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

    private val dispatcher = StandardTestDispatcher()
    private val insta = app("Insta")
    private val spotify = app("Spotify")
    private val maps = app("Maps")
    private lateinit var src: FakeAppSource
    private lateinit var settings: SettingsRepository
    private lateinit var actions: FakeActions

    private fun app(label: String) = appEntryOf(label, "pkg.${label.lowercase()}", "Main", 0L, false)

    @Before fun setUp() {
        Dispatchers.setMain(dispatcher)
        src = FakeAppSource(listOf(insta, spotify, maps))
        settings = SettingsRepository(InMemoryPrefs())
        actions = FakeActions()
    }

    @After fun tearDown() { Dispatchers.resetMain() }

    private fun TestScope.vm(): HomeViewModel {
        val repo = AppRepository(src, backgroundScope, dispatcher)
        repo.start()
        val vm = HomeViewModel(repo, settings, actions)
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

    @Test fun submitWithSeveralMatchesDoesNothing() = runTest(dispatcher) {
        val vm = vm()
        vm.onQueryChange("s"); runCurrent()   // Spotify, Insta, Maps all contain "s"
        vm.onSubmit(); runCurrent()
        assertTrue(actions.launched.isEmpty())
        assertEquals("s", vm.state.value.query)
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

    @Test fun toggleFavoriteAtSevenIsNoOp() = runTest(dispatcher) {
        repeat(7) { settings.addFavorite("x$it/Main#0") }
        val vm = vm()
        vm.toggleFavorite(maps); runCurrent()
        assertEquals(7, settings.settings.first().favorites.size)
        assertFalse(maps.id in settings.settings.first().favorites)
    }

    @Test fun listAppsSortedAndQueryBlankHasNoMatches() = runTest(dispatcher) {
        val vm = vm()
        assertEquals(listOf("Insta", "Maps", "Spotify"), vm.state.value.listApps.map { it.label })
        assertTrue(vm.state.value.matches.isEmpty())
    }
}
