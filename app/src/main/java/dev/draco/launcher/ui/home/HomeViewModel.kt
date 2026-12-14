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
    data class Done(val text: String, val collapsed: Boolean = false) : AgentCard
    data class Status(val text: String) : AgentCard
    data class Confirm(val lines: List<String>, val steps: List<PreparedStep.Ready>) : AgentCard
    data class ChooseContact(
        val call: ToolCall,
        val options: List<ContactOption>,
        val ready: List<PreparedStep.Ready> = emptyList(),
        val remaining: List<PreparedStep> = emptyList(),
        val input: String = "",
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
    val turnId: Long
    data class UserMsg(override val turnId: Long, val text: String) : ThreadItem
    data class AgentItem(override val turnId: Long, val card: AgentCard) : ThreadItem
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
    /** Turn ID of the single actionable pending card, if any. */
    val actionableTurnId: Long? = null,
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
        val actionableTurnId: Long? = null,
        val chip: DrawerChip = DrawerChip.All,
        val menuFor: AppEntry? = null,
    )

    private val local = MutableStateFlow(Local())
    private var nextTurnId = 1L
    private var agentJob: Job? = null
    private val dismissJobs = mutableMapOf<Long, Job>()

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
            actionableTurnId = l.actionableTurnId,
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
        submitHome(local.value.query)
    }

    /** Submits a transcribed voice prompt directly on home and returns its turn ID (or null if blank). */
    fun submitVoice(text: String): Long? = submitHome(text)

    private fun submitHome(raw: String): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        val history = historyFrom(local.value.thread).takeLast(HISTORY_LIMIT)
        val turnId = nextTurnId++
        supersedeInFlight()
        local.update {
            it.copy(
                query = "",
                composerOpen = false,
                thread = it.thread +
                    ThreadItem.UserMsg(turnId, text) +
                    ThreadItem.AgentItem(turnId, AgentCard.Working(THINKING_TEXT)),
                actionableTurnId = turnId,
            )
        }
        _inputResets.update { it + 1 }
        runRoute(turnId, text, history)
        return turnId
    }

    fun onAskCloud(turnId: Long) {
        val thread = local.value.thread
        val idx = findAgentIndex(thread, turnId)
        val answer = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.Answer ?: return
        if (!answer.canAskCloud) return
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(cloudWorkingLabel(answer.cloudName)))
        agentJob = viewModelScope.launch {
            val outcome = commandRouter.askCloud(answer.input, history) { src ->
                workingLabel(src)?.let { setAgentCard(turnId, AgentCard.Working(it)) }
            }
            finishTurn(turnId, resolveOutcome(answer.input, outcome))
        }
    }

    fun onConfirm(turnId: Long) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val confirm = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.Confirm ?: return
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(WORKING_TEXT), actionable = turnId)
        agentJob = viewModelScope.launch {
            val texts = toolExecutor.runAll(confirm.steps)
            val done = AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
            finishTurn(turnId, done)
        }
    }

    fun onPickContact(turnId: Long, option: ContactOption) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val choose = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.ChooseContact ?: return
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(WORKING_TEXT), actionable = turnId)
        agentJob = viewModelScope.launch {
            val chosenStep = toolExecutor.prepareChosen(choose.call, option)
            val card = resolveSteps(choose.input, choose.ready + chosenStep + choose.remaining)
            finishTurn(turnId, card)
        }
    }

    fun onPermissionResult(turnId: Long, granted: Boolean) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val thread = l.thread
        val idx = findAgentIndex(thread, turnId)
        val perm = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card as? AgentCard.NeedsPermission ?: return
        if (!granted) {
            finishTurn(turnId, AgentCard.Fallback(perm.message, perm.input))
            return
        }
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(THINKING_TEXT), actionable = turnId)
        runRoute(turnId, perm.input, history)
    }

    fun onCancelCard(turnId: Long) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (!card.isPending() && card !is AgentCard.Working) return
        agentJob?.cancel()
        agentJob = null
        finishTurn(turnId, AgentCard.Status(CANCELLED_TEXT))
    }

    fun closeThread() {
        clearJobs()
        local.update { it.copy(thread = emptyList(), actionableTurnId = null, composerOpen = false) }
    }

    fun onAskGemini() {
        systemActions.askGemini()
    }

    fun onSendToClaude(text: String = ((local.value.thread.lastOrNull() as? ThreadItem.AgentItem)?.card as? AgentCard.Fallback)?.input ?: local.value.query) {
        systemActions.sendToClaude(text)
    }

    private fun runRoute(turnId: Long, input: String, history: List<ChatTurn>) {
        agentJob = viewModelScope.launch {
            val outcome = commandRouter.route(input, history) { src ->
                workingLabel(src)?.let { setAgentCard(turnId, AgentCard.Working(it)) }
            }
            finishTurn(turnId, resolveOutcome(input, outcome))
        }
    }

    private suspend fun resolveOutcome(input: String, outcome: AgentOutcome): AgentCard = when (outcome) {
        is AgentOutcome.Answer -> {
            val cloudName = if (outcome.canAskCloud) {
                when (settingsRepository.settings.first().cloudProvider) {
                    CloudProvider.CLAUDE -> "Claude"
                    CloudProvider.GEMINI -> "Gemini"
                    CloudProvider.TERMUX_AGY -> "Antigravity"
                    CloudProvider.NONE -> null
                }
            } else {
                null
            }
            AgentCard.Answer(outcome.text, outcome.source, outcome.canAskCloud, cloudName, input)
        }
        is AgentOutcome.Failure -> AgentCard.Fallback(outcome.message, input)
        is AgentOutcome.Actions -> resolveSteps(input, toolExecutor.prepare(outcome.calls, clock()))
    }

    private suspend fun resolveSteps(
        input: String,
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
            val ready = steps.take(chooseIdx).filterIsInstance<PreparedStep.Ready>()
            val remaining = steps.drop(chooseIdx + 1)
            return AgentCard.ChooseContact(choose.call, choose.options, ready, remaining, input)
        }
        val ready = steps.filterIsInstance<PreparedStep.Ready>()
        if (ready.any { it.needsConfirm }) {
            return AgentCard.Confirm(ready.map { it.description }, ready)
        }
        val texts = toolExecutor.runAll(ready)
        return AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
    }

    private fun supersedeInFlight() {
        agentJob?.cancel()
        agentJob = null
        local.update { l ->
            var stoppedId: Long? = null
            val next = l.thread.map { item ->
                if (item is ThreadItem.AgentItem && item.card is AgentCard.Working) {
                    stoppedId = item.turnId
                    item.copy(card = AgentCard.Status(STOPPED_TEXT))
                } else {
                    item
                }
            }
            if (stoppedId == null) return@update l
            val nextActionable = if (l.actionableTurnId == stoppedId) null else l.actionableTurnId
            l.copy(thread = next, actionableTurnId = nextActionable)
        }
    }

    private fun finishTurn(turnId: Long, card: AgentCard) {
        setAgentCard(
            turnId = turnId,
            card = card,
            actionable = if (card.isPending()) turnId else null,
            clearActionableIfTerminal = !card.isPending(),
        )
        scheduleDoneCollapse(turnId, card)
    }

    private fun setAgentCard(
        turnId: Long,
        card: AgentCard,
        actionable: Long? = null,
        clearActionableIfTerminal: Boolean = false,
    ) {
        local.update { l ->
            val idx = findAgentIndex(l.thread, turnId)
            if (idx < 0) return@update l
            val nextThread = l.thread.toMutableList().apply {
                this[idx] = ThreadItem.AgentItem(turnId, card)
            }
            val nextActionable = when {
                actionable != null -> actionable
                clearActionableIfTerminal && l.actionableTurnId == turnId -> null
                else -> l.actionableTurnId
            }
            l.copy(thread = nextThread, actionableTurnId = nextActionable)
        }
    }

    private fun scheduleDoneCollapse(turnId: Long, card: AgentCard) {
        if (card !is AgentCard.Done || card.collapsed) return
        dismissJobs.remove(turnId)?.cancel()
        dismissJobs[turnId] = viewModelScope.launch {
            delay(DONE_DISMISS_MS)
            local.update { l ->
                val idx = findAgentIndex(l.thread, turnId)
                if (idx < 0) return@update l
                val current = (l.thread[idx] as? ThreadItem.AgentItem)?.card
                if (current != card) return@update l
                val nextThread = l.thread.toMutableList().apply {
                    this[idx] = ThreadItem.AgentItem(turnId, card.copy(collapsed = true))
                }
                l.copy(thread = nextThread)
            }
            dismissJobs.remove(turnId)
        }
    }

    private fun findAgentIndex(thread: List<ThreadItem>, turnId: Long): Int =
        thread.indexOfFirst { it is ThreadItem.AgentItem && it.turnId == turnId }

    private fun clearJobs() {
        agentJob?.cancel()
        agentJob = null
        dismissJobs.values.forEach { it.cancel() }
        dismissJobs.clear()
    }

    private fun AgentCard.isPending(): Boolean =
        this is AgentCard.Confirm || this is AgentCard.ChooseContact || this is AgentCard.NeedsPermission

    private fun cloudWorkingLabel(cloudName: String?): String = when (cloudName) {
        "Claude" -> "Asking Claude…"
        "Gemini" -> "Asking Gemini (cloud)…"
        "Antigravity" -> "Asking Antigravity…"
        else -> WORKING_TEXT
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
        Source.TERMUX_AGY -> "Asking Antigravity…"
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
        clearJobs()
        reset(clearThread = true)
    }

    fun openApp(app: AppEntry) {
        appActions.launch(app)
        viewModelScope.launch { launchStats.record(app.id) }
        clearJobs()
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
        local.update {
            Local(
                thread = if (clearThread) emptyList() else it.thread,
                actionableTurnId = if (clearThread) null else it.actionableTurnId,
            )
        }
        _inputResets.update { it + 1 }
    }

    companion object {
        private const val HISTORY_LIMIT = 6
        private const val DONE_DISMISS_MS = 3_000L
        private const val THINKING_TEXT = "Thinking…"
        private const val WORKING_TEXT = "Working…"
        private const val STOPPED_TEXT = "Stopped"
        private const val CANCELLED_TEXT = "Cancelled"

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
