package dev.draco.launcher.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.draco.launcher.AppGraph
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
import dev.draco.launcher.apps.AppCategory
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppMatch
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.settings.CloudProvider
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.MAX_FAVORITES
import dev.draco.launcher.settings.SettingsRepository
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Result card shown in the agent chat thread above the bar. */
sealed interface AgentCard {
    data class Working(val label: String) : AgentCard
    data class Answer(
        val text: String,
        val source: Source,
        val canAskCloud: Boolean,
        val cloudName: String?,
        val input: String,
    ) : AgentCard
    data class Done(val text: String) : AgentCard
    data class Confirm(val lines: List<String>, val steps: List<PreparedStep.Ready>) : AgentCard
    data class ChooseContact(
        val call: ToolCall,
        val options: List<ContactOption>,
        val rest: List<ToolCall>,
    ) : AgentCard
    data class NeedsPermission(
        val permission: String,
        val message: String,
        val input: String,
    ) : AgentCard
    data class Fallback(val message: String, val input: String) : AgentCard
}

/** Item in the home agent chat thread. */
sealed interface ThreadItem {
    data class UserMsg(val text: String) : ThreadItem
    data class AgentItem(val card: AgentCard) : ThreadItem
}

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
    /** The home agent bar has focus (keyboard up); the drawer stays closed. */
    val composerOpen: Boolean = false,
    val thread: List<ThreadItem> = emptyList(),
    /** The latest agent item in [thread], if any. */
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
    private val commandRouter: AgentRouter,
    private val toolExecutor: StepExecutor,
    private val systemActions: AssistantHandoff,
    private val clock: () -> LocalDateTime = { LocalDateTime.now() },
    /** Search and derivation run here, never on the main thread. */
    compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    private data class Local(
        val query: String = "",
        val drawerOpen: Boolean = false,
        val composerOpen: Boolean = false,
        val thread: List<ThreadItem> = emptyList(),
        val chip: DrawerChip = DrawerChip.All,
        val menuFor: AppEntry? = null,
    )

    private val local = MutableStateFlow(Local())
    private var agentJob: Job? = null
    private var dismissJob: Job? = null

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
            thread = l.thread,
            card = (l.thread.lastOrNull() as? ThreadItem.AgentItem)?.card,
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

    /** In the drawer, Enter opens the top match. On home, it always sends to the agent chat. */
    fun onSubmit() {
        if (local.value.drawerOpen) {
            val top = AppSearch.filter(local.value.query, appRepository.apps.value).firstOrNull()?.app ?: return
            openApp(top)
            return
        }
        val text = local.value.query.trim()
        if (text.isEmpty()) return

        val history = historyFrom(local.value.thread).takeLast(HISTORY_LIMIT)
        val replyIndex = local.value.thread.size + 1
        local.update { it.copy(query = "", thread = it.thread + ThreadItem.UserMsg(text)) }
        _inputResets.update { it + 1 }
        runRoute(text, history, replyIndex)
    }

    fun onAskCloud() {
        val thread = local.value.thread
        val idx = thread.lastIndex
        val answer = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.Answer ?: return
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        dismissJob?.cancel()
        agentJob?.cancel()
        agentJob = viewModelScope.launch {
            val outcome = commandRouter.askCloud(answer.input, history) { src ->
                workingLabel(src)?.let { setAgentItem(idx, AgentCard.Working(it)) }
            }
            val card = resolveOutcome(answer.input, outcome)
            setAgentItem(idx, card)
            scheduleDoneDismissIfNeeded(idx, card)
        }
    }

    fun onConfirm() {
        val thread = local.value.thread
        val idx = thread.lastIndex
        val confirm = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.Confirm ?: return
        dismissJob?.cancel()
        agentJob?.cancel()
        agentJob = viewModelScope.launch {
            val texts = toolExecutor.runAll(confirm.steps)
            val done = AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
            setAgentItem(idx, done)
            scheduleDoneDismissIfNeeded(idx, done)
        }
    }

    fun onPickContact(option: ContactOption) {
        val thread = local.value.thread
        val idx = thread.lastIndex
        val choose = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.ChooseContact ?: return
        val input = (thread.getOrNull(idx - 1) as? ThreadItem.UserMsg)?.text.orEmpty()
        dismissJob?.cancel()
        agentJob?.cancel()
        agentJob = viewModelScope.launch {
            val chosenStep = toolExecutor.prepareChosen(choose.call, option)
            val restSteps = if (choose.rest.isEmpty()) emptyList() else toolExecutor.prepare(choose.rest, clock())
            val calls = listOf(choose.call) + choose.rest
            val card = resolveSteps(input, calls, listOf(chosenStep) + restSteps)
            setAgentItem(idx, card)
            scheduleDoneDismissIfNeeded(idx, card)
        }
    }

    fun onPermissionResult(granted: Boolean) {
        val thread = local.value.thread
        val idx = thread.lastIndex
        val perm = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.NeedsPermission ?: return
        if (!granted) {
            setAgentItem(idx, AgentCard.Fallback(perm.message, perm.input))
            return
        }
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        runRoute(perm.input, history, idx)
    }

    fun onCancelCard() {
        dismissJob?.cancel()
        agentJob?.cancel()
        local.update { l ->
            val t = l.thread
            if (t.isEmpty()) return@update l
            val next = when {
                t.size == 2 && t[0] is ThreadItem.UserMsg && t[1] is ThreadItem.AgentItem -> emptyList()
                t.last() is ThreadItem.AgentItem -> t.dropLast(1)
                else -> t
            }
            l.copy(thread = next)
        }
    }

    fun closeThread() {
        dismissJob?.cancel()
        agentJob?.cancel()
        local.update { it.copy(thread = emptyList(), composerOpen = false) }
    }

    fun onAskGemini() {
        systemActions.askGemini()
    }

    fun onSendToClaude(text: String = ((local.value.thread.lastOrNull() as? ThreadItem.AgentItem)?.card as? AgentCard.Fallback)?.input ?: local.value.query) {
        systemActions.sendToClaude(text)
    }

    private fun runRoute(input: String, history: List<ChatTurn>, replyIndex: Int) {
        dismissJob?.cancel()
        agentJob?.cancel()
        agentJob = viewModelScope.launch {
            val outcome = commandRouter.route(input, history) { src ->
                workingLabel(src)?.let { setAgentItem(replyIndex, AgentCard.Working(it)) }
            }
            val card = resolveOutcome(input, outcome)
            setAgentItem(replyIndex, card)
            scheduleDoneDismissIfNeeded(replyIndex, card)
        }
    }

    private suspend fun resolveOutcome(input: String, outcome: AgentOutcome): AgentCard = when (outcome) {
        is AgentOutcome.Answer -> {
            val cloudName = if (outcome.canAskCloud) {
                when (settingsRepository.settings.first().cloudProvider) {
                    CloudProvider.CLAUDE -> "Claude"
                    CloudProvider.GEMINI -> "Gemini"
                    CloudProvider.NONE -> null
                }
            } else {
                null
            }
            AgentCard.Answer(outcome.text, outcome.source, outcome.canAskCloud, cloudName, input)
        }
        is AgentOutcome.Failure -> AgentCard.Fallback(outcome.message, input)
        is AgentOutcome.Actions -> resolveSteps(input, outcome.calls, toolExecutor.prepare(outcome.calls, clock()))
    }

    private suspend fun resolveSteps(
        input: String,
        calls: List<ToolCall>,
        steps: List<PreparedStep>,
    ): AgentCard {
        val unavailPerm = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull { it.permission != null }
        if (unavailPerm != null) {
            return AgentCard.NeedsPermission(unavailPerm.permission!!, unavailPerm.message, input)
        }
        val unavailOther = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull()
        if (unavailOther != null) {
            return AgentCard.Fallback(unavailOther.message, input)
        }
        val chooseIdx = steps.indexOfFirst { it is PreparedStep.ChooseContact }
        if (chooseIdx >= 0) {
            val choose = steps[chooseIdx] as PreparedStep.ChooseContact
            val rest = calls.filterIndexed { i, _ -> i != chooseIdx }
            return AgentCard.ChooseContact(choose.call, choose.options, rest)
        }
        val ready = steps.filterIsInstance<PreparedStep.Ready>()
        if (ready.any { it.needsConfirm }) {
            return AgentCard.Confirm(ready.map { it.description }, ready)
        }
        val texts = toolExecutor.runAll(ready)
        return AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
    }

    private fun setAgentItem(index: Int, card: AgentCard) {
        local.update { l ->
            val t = l.thread
            val item = ThreadItem.AgentItem(card)
            val next = when {
                index < t.size -> t.toMutableList().apply { this[index] = item }
                index == t.size -> t + item
                else -> return@update l
            }
            l.copy(thread = next)
        }
    }

    private fun scheduleDoneDismissIfNeeded(index: Int, card: AgentCard) {
        if (card !is AgentCard.Done) return
        dismissJob?.cancel()
        dismissJob = viewModelScope.launch {
            delay(DONE_DISMISS_MS)
            local.update { l ->
                val t = l.thread
                if (index != t.lastIndex || (t.getOrNull(index) as? ThreadItem.AgentItem)?.card != card) {
                    return@update l
                }
                val next = if (t.size == 2 && t[0] is ThreadItem.UserMsg) emptyList() else t.dropLast(1)
                l.copy(thread = next)
            }
        }
    }

    private fun historyFrom(items: List<ThreadItem>): List<ChatTurn> = items.mapNotNull { item ->
        when (item) {
            is ThreadItem.UserMsg -> ChatTurn(fromUser = true, text = item.text)
            is ThreadItem.AgentItem -> when (val c = item.card) {
                is AgentCard.Answer -> ChatTurn(fromUser = false, text = c.text)
                is AgentCard.Done -> ChatTurn(fromUser = false, text = c.text)
                else -> null
            }
        }
    }

    private fun workingLabel(source: Source): String? = when (source) {
        Source.NANO -> "Thinking…"
        Source.CLOUD_CLAUDE -> "Asking Claude…"
        Source.CLOUD_GEMINI -> "Asking Gemini (cloud)…"
        Source.LOCAL -> null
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

    fun closeDrawer() { reset(clearThread = false) }

    /** Home pressed while already home: clear query, thread, drawer, chip and menu. */
    fun onHomePressed() {
        dismissJob?.cancel()
        agentJob?.cancel()
        reset(clearThread = true)
    }

    fun openApp(app: AppEntry) {
        appActions.launch(app)
        viewModelScope.launch { launchStats.record(app.id) }
        dismissJob?.cancel()
        agentJob?.cancel()
        reset(clearThread = true)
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

    /** Clears query, drawer, chip and menu; optionally clears the chat thread. */
    private fun reset(clearThread: Boolean) {
        local.update { Local(thread = if (clearThread) emptyList() else it.thread) }
        _inputResets.update { it + 1 }
    }

    companion object {
        private const val HISTORY_LIMIT = 6
        private const val DONE_DISMISS_MS = 3_000L

        val Factory: ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T =
                HomeViewModel(
                    appRepository = AppGraph.appRepository,
                    settingsRepository = AppGraph.settingsRepository,
                    appActions = AppGraph.appLauncher,
                    launchStats = AppGraph.launchStats,
                    commandRouter = AppGraph.commandRouter,
                    toolExecutor = AppGraph.toolExecutor,
                    systemActions = AppGraph.systemActions,
                ) as T
        }
    }
}
