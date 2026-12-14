package dev.draco.launcher.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.draco.launcher.AppGraph
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppCategory
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppMatch
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.MAX_FAVORITES
import dev.draco.launcher.settings.SettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Result card shown above the agent bar. Variants arrive with the agent (Task 14). */
sealed interface AgentCard

/** Filter chips above the drawer panels. */
sealed interface DrawerChip {
    data object All : DrawerChip
    data object Work : DrawerChip
    data class Category(val category: AppCategory) : DrawerChip
}

data class HomeUiState(
    val favorites: List<AppEntry> = emptyList(),
    /** Every non-hidden app, A–Z. */
    val listApps: List<AppEntry> = emptyList(),
    val query: String = "",
    val matches: List<AppMatch> = emptyList(),
    val drawerOpen: Boolean = false,
    /** The home agent bar has focus (keyboard up, suggestions above the bar); the drawer stays closed. */
    val composerOpen: Boolean = false,
    val card: AgentCard? = null,
    val settings: LauncherSettings = LauncherSettings(),
    /** Up to 4 most-launched apps (hidden and uninstalled skipped). */
    val recent: List<AppEntry> = emptyList(),
    /** All, Work (only with work apps), then one chip per non-empty category. */
    val chips: List<DrawerChip> = listOf(DrawerChip.All),
    val selectedChip: DrawerChip = DrawerChip.All,
    /** Non-hidden apps matching [selectedChip], A–Z. */
    val gridApps: List<AppEntry> = emptyList(),
    /** The app whose long-press menu is open; one menu for the whole screen. */
    val menuFor: AppEntry? = null,
)

class HomeViewModel(
    private val appRepository: AppRepository,
    private val settingsRepository: SettingsRepository,
    private val appActions: AppActions,
    private val launchStats: LaunchStats,
    /** Search and derivation run here, never on the main thread. */
    compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private data class Local(
        val query: String = "",
        val drawerOpen: Boolean = false,
        val composerOpen: Boolean = false,
        val card: AgentCard? = null,
        val chip: DrawerChip = DrawerChip.All,
        val menuFor: AppEntry? = null,
    )

    private val local = MutableStateFlow(Local())

    private val _inputResets = MutableStateFlow(0)

    /** Bumped whenever the VM clears the query; the UI owns the text field and clears it on change. */
    val inputResets: StateFlow<Int> = _inputResets

    val state: StateFlow<HomeUiState> =
        combine(appRepository.apps, settingsRepository.settings, local, launchStats.ranked) { apps, settings, l, ranked ->
            derive(apps, settings, l, ranked)
        }.flowOn(compute).stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    private fun derive(apps: List<AppEntry>, settings: LauncherSettings, l: Local, ranked: List<String>): HomeUiState {
        val byId = apps.associateBy { it.id }
        val hidden = settings.hidden
        val visible = if (hidden.isEmpty()) apps else apps.filter { it.id !in hidden }
        val chips = buildList {
            add(DrawerChip.All)
            if (visible.any { it.isWork }) add(DrawerChip.Work)
            val present = visible.mapTo(HashSet()) { it.category }
            for (c in AppCategory.entries) if (c != AppCategory.OTHER && c in present) add(DrawerChip.Category(c))
        }
        val chip = if (l.chip in chips) l.chip else DrawerChip.All
        val grid = when (chip) {
            DrawerChip.All -> visible
            DrawerChip.Work -> visible.filter { it.isWork }
            is DrawerChip.Category -> visible.filter { it.category == chip.category }
        }
        val recent = ArrayList<AppEntry>(LaunchStats.RECENT)
        for (id in ranked) {
            if (recent.size == LaunchStats.RECENT) break
            val app = byId[id] ?: continue
            if (id !in hidden) recent += app
        }
        return HomeUiState(
            favorites = settings.favorites.take(MAX_FAVORITES).mapNotNull { byId[it] },
            listApps = visible,
            query = l.query,
            matches = AppSearch.filter(l.query, apps),
            drawerOpen = l.drawerOpen,
            composerOpen = l.composerOpen,
            card = l.card,
            settings = settings,
            recent = recent,
            chips = chips,
            selectedChip = chip,
            gridApps = grid,
            menuFor = l.menuFor?.let { byId[it.id] },
        )
    }

    fun onQueryChange(q: String) {
        local.update { it.copy(query = q) }
    }

    /** Stage 1: opens the app when exactly one matches. The agent takes over in Task 13. */
    fun onSubmit() {
        val matches = AppSearch.filter(local.value.query, appRepository.apps.value)
        if (matches.size == 1) openApp(matches[0].app)
    }

    /**
     * Only from the swipe-up gesture; the agent bar opens the composer instead. Any composer text is
     * cleared so the drawer opens on its panels, not a filtered grid.
     */
    fun openDrawer() {
        val hadText = local.value.query.isNotEmpty()
        local.update { it.copy(drawerOpen = true, composerOpen = false, query = "") }
        if (hadText) _inputResets.update { it + 1 }
    }

    /** The home agent bar got focus: type in place on home, the drawer stays closed. */
    fun openComposer() { local.update { it.copy(composerOpen = true, drawerOpen = false) } }

    /** Back or a tap outside: drop focus and keyboard, keep the typed text. */
    fun closeComposer() { local.update { it.copy(composerOpen = false) } }

    fun selectChip(c: DrawerChip) { local.update { it.copy(chip = c) } }

    fun showMenu(app: AppEntry) { local.update { it.copy(menuFor = app) } }

    fun dismissMenu() { local.update { it.copy(menuFor = null) } }

    fun closeDrawer() { reset(card = local.value.card) }

    fun onCancelCard() { local.update { it.copy(card = null) } }

    /** Home pressed while already home: clear query, card and drawer. */
    fun onHomePressed() { reset(card = null) }

    fun openApp(app: AppEntry) {
        appActions.launch(app)
        viewModelScope.launch { launchStats.record(app.id) }
        reset(card = null)
    }

    fun openInfo(app: AppEntry) = appActions.openInfo(app)

    fun uninstall(app: AppEntry) = appActions.uninstall(app)

    /** Adds or removes [app]; adding when [dev.draco.launcher.settings.MAX_FAVORITES] exist is a no-op. */
    fun toggleFavorite(app: AppEntry) {
        viewModelScope.launch {
            if (app.id in settingsRepository.settings.first().favorites) settingsRepository.removeFavorite(app.id)
            else settingsRepository.addFavorite(app.id)
        }
    }

    fun toggleHidden(app: AppEntry) {
        viewModelScope.launch {
            val hidden = app.id in settingsRepository.settings.first().hidden
            settingsRepository.setHidden(app.id, !hidden)
        }
    }

    /** Clears query, drawer, chip and menu; keeps [card]. */
    private fun reset(card: AgentCard?) {
        local.value = Local(card = card)
        _inputResets.update { it + 1 }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                HomeViewModel(
                    AppGraph.appRepository,
                    AppGraph.settingsRepository,
                    AppGraph.appLauncher,
                    AppGraph.launchStats,
                ) as T
        }
    }
}
