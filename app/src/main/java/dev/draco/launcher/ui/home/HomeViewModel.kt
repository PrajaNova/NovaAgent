package dev.draco.launcher.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.draco.launcher.AppGraph
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppMatch
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.SettingsRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Result card shown above the agent bar. Variants arrive with the agent (Task 14). */
sealed interface AgentCard

data class HomeUiState(
    val favorites: List<AppEntry> = emptyList(),
    val listApps: List<AppEntry> = emptyList(),
    val query: String = "",
    val matches: List<AppMatch> = emptyList(),
    val drawerOpen: Boolean = false,
    val card: AgentCard? = null,
    val settings: LauncherSettings = LauncherSettings(),
)

class HomeViewModel(
    private val appRepository: AppRepository,
    private val settingsRepository: SettingsRepository,
    private val appActions: AppActions,
) : ViewModel() {

    private data class Local(val query: String = "", val drawerOpen: Boolean = false, val card: AgentCard? = null)

    private val local = MutableStateFlow(Local())

    private val _inputResets = MutableStateFlow(0)

    /** Bumped whenever the VM clears the query; the UI owns the text field and clears it on change. */
    val inputResets: StateFlow<Int> = _inputResets

    val state: StateFlow<HomeUiState> =
        combine(appRepository.apps, settingsRepository.settings, local) { apps, settings, l ->
            val byId = apps.associateBy { it.id }
            HomeUiState(
                favorites = settings.favorites.mapNotNull { byId[it] },
                listApps = if (settings.hidden.isEmpty()) apps else apps.filter { it.id !in settings.hidden },
                query = l.query,
                matches = AppSearch.filter(l.query, apps),
                drawerOpen = l.drawerOpen,
                card = l.card,
                settings = settings,
            )
        }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    fun onQueryChange(q: String) {
        local.update { it.copy(query = q) }
    }

    /** Stage 1: opens the app when exactly one matches. The agent takes over in Task 13. */
    fun onSubmit() {
        val matches = AppSearch.filter(local.value.query, appRepository.apps.value)
        if (matches.size == 1) openApp(matches[0].app)
    }

    fun openDrawer() { local.update { it.copy(drawerOpen = true) } }

    fun closeDrawer() { reset(card = local.value.card) }

    fun onCancelCard() { local.update { it.copy(card = null) } }

    /** Home pressed while already home: clear query, card and drawer. */
    fun onHomePressed() { reset(card = null) }

    fun openApp(app: AppEntry) {
        appActions.launch(app)
        reset(card = null)
    }

    fun openInfo(app: AppEntry) = appActions.openInfo(app)

    fun uninstall(app: AppEntry) = appActions.uninstall(app)

    /** Adds or removes [app]; adding when 7 favourites exist is a no-op. */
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

    private fun reset(card: AgentCard?) {
        local.value = Local(card = card)
        _inputResets.update { it + 1 }
    }

    companion object {
        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                HomeViewModel(AppGraph.appRepository, AppGraph.settingsRepository, AppGraph.appLauncher) as T
        }
    }
}
