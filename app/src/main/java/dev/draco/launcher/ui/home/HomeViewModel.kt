package dev.draco.launcher.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import dev.draco.launcher.AppGraph
import dev.draco.launcher.agent.AgentOutcome
import dev.draco.launcher.agent.AgentRouter
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.PermissionPolicy
import dev.draco.launcher.agent.PolicyDecision
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.TurnEngine
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.mcp.McpToolResult
import dev.draco.launcher.agent.relay.RelayHealth
import dev.draco.launcher.agent.exec.AssistantHandoff
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.StepExecutor
import dev.draco.launcher.agent.tools.gateSharedFile
import dev.draco.launcher.agent.tools.sharedRoot
import dev.draco.launcher.apps.AppActions
import dev.draco.launcher.apps.AppCategory
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppMatch
import dev.draco.launcher.apps.AppRepository
import dev.draco.launcher.apps.AppSearch
import dev.draco.launcher.apps.LaunchStats
import dev.draco.launcher.settings.Brain
import dev.draco.launcher.settings.CloudProvider
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.settings.MAX_FAVORITES
import dev.draco.launcher.settings.SettingsRepository
import dev.draco.launcher.ui.chat.ChatMedia
import dev.draco.launcher.ui.chat.Markdown
import dev.draco.launcher.ui.chat.MdBlock
import dev.draco.launcher.ui.chat.MdBlockList
import dev.draco.launcher.ui.chat.chatMediaOf
import dev.draco.launcher.ui.chat.extractFileCardsFromText
import dev.draco.launcher.ui.chat.normalizedPathKey
import dev.draco.launcher.voice.SpeechTurnEvent
import dev.draco.launcher.voice.VisibleVoiceCard
import dev.draco.launcher.voice.VoiceChatHost
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Result card shown in the agent chat thread above the bar. */
sealed interface AgentCard {
    data class Working(val label: String) : AgentCard
    data class Answer(
        val text: String,
        val source: Source,
        val canAskCloud: Boolean,
        val cloudName: String?,
        val input: String,
        val moreOnScreen: Boolean = false,
    ) : AgentCard
    data class Done(val text: String, val collapsed: Boolean = false) : AgentCard
    data class Status(val text: String) : AgentCard
    data class Confirm(
        val lines: List<String>,
        val steps: List<PreparedStep.Ready>,
        val cancelPrimary: Boolean = false,
        val voiceConfirmable: Boolean = !cancelPrimary,
        val id: Long = 0L,
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
    ) : AgentCard
    data class ChooseContact(
        val call: ToolCall,
        val options: List<ContactOption>,
        val ready: List<PreparedStep.Ready> = emptyList(),
        val remaining: List<PreparedStep> = emptyList(),
        val input: String = "",
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
        /** Carried to the Confirm card after the pick: an always-tap action stays tap-only. */
        val cancelPrimary: Boolean = false,
    ) : AgentCard
    data class NeedsPermission(
        val permission: String,
        val message: String,
        val input: String,
        val requestSeq: Long = 0L,
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
    ) : AgentCard
    data class Fallback(val message: String, val input: String) : AgentCard

    /** A streamed agent turn (agy over ACP); built up from [dev.draco.launcher.agent.TurnEvent]s. */
    data class Stream(
        val input: String,
        val text: String = "",
        /** Parsed markdown blocks for [text]; published with [text] at <= 10 Hz and on Done/Failed/Stop. */
        val blocks: MdBlockList = MdBlockList(),
        /** Hidden unless "show thinking" is toggled. */
        val thoughts: String = "",
        /** Tool-call rows, oldest first, updated in place by id. */
        val progress: List<ProgressRow> = emptyList(),
        /** Images and file cards attached by the agent or detected in the final reply. */
        val media: List<ChatMedia> = emptyList(),
        /** Every permission request of this turn, oldest first; answered ones keep their answer. */
        val permissions: List<PermissionPrompt> = emptyList(),
        /** Active MCP tool card waiting for user action (Confirm / ChooseContact / NeedsPermission). */
        val toolCard: AgentCard? = null,
        /** [permissionClockMs] when [toolCard] became visible; taps count from [PERMISSION_ARM_MS] later. */
        val toolCardShownAtMs: Long = 0L,
        /** Additional MCP tool requests queued behind [toolCard]. */
        val queuedTools: Int = 0,
        val status: String? = null,
        val failed: Failure? = null,
        val running: Boolean = true,
        val moreOnScreen: Boolean = false,
    ) : AgentCard {
        data class Failure(val message: String, val retryable: Boolean, val action: TurnAction? = null)

        /** The prompt on screen: the oldest unanswered one, else the last answered one. */
        val permission: PermissionPrompt?
            get() = permissions.firstOrNull { it.answer == null } ?: permissions.lastOrNull()

        /** Unanswered prompts waiting behind [permission]. */
        val queuedPermissions: Int
            get() = (permissions.count { it.answer == null } - 1).coerceAtLeast(0)

        /** A running turn waits on the owner. */
        val awaitingAnswer: Boolean
            get() = running && (permissions.any { it.answer == null } || toolCard != null)
    }
}

data class ProgressRow(val id: String, val title: String, val status: String)

/** An agent permission request shown on a [AgentCard.Stream]. */
data class PermissionPrompt(
    val req: AcpEvent.PermissionRequest,
    /** The tool title. */
    val title: String,
    /** The shell command; null for non-shell tools or when it can't be extracted. */
    val command: String?,
    /** What will run, shown in monospace: [command], else the tool name plus its input JSON. Never blank. */
    val detail: String,
    /** True when [detail] is the shell command. */
    val detailIsCommand: Boolean,
    /** The untruncated detail when [detail] was cut to [PERMISSION_DETAIL_MAX]; null when nothing was cut. */
    val detailFull: String?,
    /** Null hides "Always allow". */
    val alwaysKey: String?,
    /** What "Always allow <label>" names: the program(s), or "<tool> in phone storage". */
    val alwaysLabel: String?,
    /** Policy says this always asks (shown with a red "risky" tag). */
    val risky: Boolean,
    /** The agent's allow_once option; null hides Allow once and Always allow. */
    val allowOnceId: String?,
    val denyId: String?,
    /** Null while waiting for a tap; then what was chosen. */
    val answer: String? = null,
    /** [permissionClockMs] when this prompt became the one on screen; taps count from [PERMISSION_ARM_MS] later. */
    val shownAtMs: Long = 0L,
)

/** Taps on a permission card are ignored this long after the prompt appears or changes. */
const val PERMISSION_ARM_MS = 600L

/** Monotonic clock for [PermissionPrompt.shownAtMs], shared by the VM and the card. */
fun permissionClockMs(): Long = System.nanoTime() / 1_000_000

enum class PermissionChoice { ONCE, ALWAYS, DENY }

internal fun permissionPromptOf(ev: TurnEvent.Permission): PermissionPrompt {
    val req = ev.req
    val key = (ev.decision as? PolicyDecision.Ask)?.allowAlwaysKey
    val options = req.options
    val command = PermissionPolicy.shellCommandOf(req)
    val full = command ?: inputDetailOf(req)
    val cut = full.length > PERMISSION_DETAIL_MAX
    return PermissionPrompt(
        req = req,
        title = req.toolCall.title.trim().ifEmpty { "Tool" },
        command = command,
        detail = if (cut) full.take(PERMISSION_DETAIL_MAX - 1) + "…" else full,
        detailIsCommand = command != null,
        detailFull = if (cut) full else null,
        alwaysKey = key,
        alwaysLabel = key?.let(PermissionPolicy::alwaysLabelOf),
        risky = ev.decision is PolicyDecision.AlwaysAsk,
        // Only a real allow_once option: never turn "allow always" into a one-time allow.
        allowOnceId = options.firstOrNull { it.kind == "allow_once" }?.optionId,
        denyId = (options.firstOrNull { it.kind == "reject_once" } ?: options.firstOrNull { it.kind.startsWith("reject") })
            ?.optionId,
    )
}

/** Tool name plus pretty-printed input, for requests whose command can't be extracted. */
private fun inputDetailOf(req: AcpEvent.PermissionRequest): String {
    val name = PermissionPolicy.toolNameOf(req) ?: req.toolCall.title.trim().ifEmpty { "Tool" }
    val input = req.toolCall.rawInput?.takeUnless { it is JsonNull }
        ?: return "$name\n(no input details sent by the agent)"
    return name + "\n" + PRETTY_JSON.encodeToString(JsonElement.serializer(), expandJsonStrings(input))
}

/** Replaces string values that hold a JSON object or array (e.g. `"Arguments": "{...}"`) with the parsed JSON. */
private fun expandJsonStrings(elem: JsonElement): JsonElement = when (elem) {
    is JsonObject -> JsonObject(elem.mapValues { (_, v) -> expandJsonStrings(v) })
    is JsonArray -> JsonArray(elem.map(::expandJsonStrings))
    is JsonPrimitive -> {
        val text = elem.takeIf { it.isString }?.content?.trim()
        val parsed = if (text != null && (text.startsWith("{") || text.startsWith("["))) {
            runCatching { PRETTY_JSON.parseToJsonElement(text) }.getOrNull()
        } else {
            null
        }
        parsed?.let(::expandJsonStrings) ?: elem
    }
}

@OptIn(ExperimentalSerializationApi::class)
private val PRETTY_JSON = Json {
    prettyPrint = true
    prettyPrintIndent = "  "
}

/** Longest permission detail shown before "Show all". */
internal const val PERMISSION_DETAIL_MAX = 600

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
    /** Drives the dot on the brain chip. */
    val relayHealth: RelayHealth = RelayHealth.DOWN,
    /** Some running turn shows an unanswered permission prompt: the thread stops following the bottom. */
    val permissionPending: Boolean = false,
    /** True once [SettingsRepository.settings] has emitted the persisted settings. */
    val settingsLoaded: Boolean = false,
    /** Phone is the brain and its model isn't downloaded: the "Download the phone brain" chip. */
    val phoneBrainNudge: Boolean = false,
)

class HomeViewModel(
    private val appRepository: AppRepository,
    private val settingsRepository: SettingsRepository,
    private val appActions: AppActions,
    private val launchStats: LaunchStats,
    private val commandRouter: AgentRouter,
    private val toolExecutor: StepExecutor,
    private val systemActions: AssistantHandoff,
    private val engine: TurnEngine,
    relayHealth: StateFlow<RelayHealth> = MutableStateFlow(RelayHealth.DOWN),
    private val clock: () -> LocalDateTime = { LocalDateTime.now() },
    /** Search, derivation, and markdown parsing run here, never on the main thread. */
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    /** Filesystem path canonicalization runs here, never on the main thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val parseMarkdown: (String) -> List<MdBlock> = Markdown::parse,
    /** True while the phone brain's model is neither downloaded nor downloading. */
    phoneBrainMissing: Flow<Boolean> = flowOf(false),
) : ViewModel(), VoiceChatHost {

    private data class Local(
        val query: String = "",
        val drawerOpen: Boolean = false,
        val composerOpen: Boolean = false,
        val thread: List<ThreadItem> = emptyList(),
        val actionableTurnId: Long? = null,
        val actionableShownAtMs: Long = 0L,
        val chip: DrawerChip = DrawerChip.All,
        val menuFor: AppEntry? = null,
    )

    private val local = MutableStateFlow(Local())
    private var nextTurnId = 1L
    private var cardSeq = 0L
    private var permissionRequestSeq = 0L

    private val _speechTurns = MutableSharedFlow<SpeechTurnEvent>(extraBufferCapacity = 16)
    override val speechTurns: kotlinx.coroutines.flow.Flow<SpeechTurnEvent> = _speechTurns.asSharedFlow()
    private val speechChannels = mutableMapOf<Long, Channel<String>>()

    /** One job per turn, so stopping one card never strands another turn's work (Stage 1 finding). */
    private val turnJobs = mutableMapOf<Long, Job>()

    /** Turns whose engine flow is still being collected (until its Done/Failed). */
    private val engineTurns = mutableSetOf<Long>()
    private val dismissJobs = mutableMapOf<Long, Job>()
    private val parseJobs = mutableMapOf<Long, Job>()
    private val lastParseAtMs = mutableMapOf<Long, Long>()
    private val parsedTextByTurn = mutableMapOf<Long, String>()
    private val textBuffers = mutableMapOf<Long, StringBuilder>()

    private class PendingTool(
        val call: ToolCall,
        val reply: CompletableDeferred<McpToolResult>,
        var onReplyDispose: DisposableHandle? = null,
        val requireConfirm: Boolean = false,
        val accepted: CompletableDeferred<Unit>? = null,
    )

    private val toolQueues = mutableMapOf<Long, ArrayDeque<PendingTool>>()
    private val activeTools = mutableMapOf<Long, PendingTool>()
    private val toolJobs = mutableMapOf<Long, Job>()

    private val _inputResets = MutableStateFlow(0)

    /** Bumped whenever the VM clears the query; the UI owns the text field and clears it on change. */
    val inputResets: StateFlow<Int> = _inputResets

    val state: StateFlow<HomeUiState> =
        combine(
            appRepository.apps,
            settingsRepository.settings,
            local,
            launchStats.ranked,
            combine(relayHealth, phoneBrainMissing.onStart { emit(false) }, ::Pair),
        ) { apps, settings, l, ranked, (health, missing) ->
            derive(apps, settings, l, ranked).copy(
                relayHealth = health,
                phoneBrainNudge = missing && settings.brain == Brain.PHONE,
            )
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
            permissionPending = l.thread.any { ((it as? ThreadItem.AgentItem)?.card as? AgentCard.Stream)?.awaitingAnswer == true },
            actionableTurnId = l.actionableTurnId,
            settings = settings,
            recent = recent,
            chips = chips,
            selectedChip = chip,
            gridApps = grid,
            menuFor = l.menuFor?.let { byId[it.id] },
            settingsLoaded = true,
        )
    }

    fun dismissTalkHint() {
        if (state.value.settings.talkHintShown) return
        viewModelScope.launch { settingsRepository.setTalkHintShown(true) }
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
        submitHome(local.value.query, fromVoice = false)
    }

    /** Submits a transcribed voice prompt directly on home and returns its turn ID (or null if blank). */
    override fun submitFromVoice(text: String): Long? = submitHome(text, fromVoice = true)

    /** Submits a transcribed voice prompt directly on home and returns its turn ID (or null if blank). */
    fun submitVoice(text: String): Long? = submitFromVoice(text)

    private fun submitHome(raw: String, fromVoice: Boolean): Long? {
        val text = raw.trim()
        if (text.isEmpty()) return null

        val history = historyFrom(local.value.thread).takeLast(HISTORY_LIMIT)
        val turnId = nextTurnId++
        supersedeInFlight()
        speechChannels[turnId] = Channel(Channel.UNLIMITED)
        while (speechChannels.size > SPEECH_CHANNEL_LIMIT) {
            val oldest = speechChannels.keys.firstOrNull { it != turnId } ?: break
            speechChannels.remove(oldest)?.close()
        }
        local.update {
            it.copy(
                query = "",
                composerOpen = false,
                thread = it.thread +
                    ThreadItem.UserMsg(turnId, text) +
                    ThreadItem.AgentItem(turnId, AgentCard.Working(THINKING_TEXT)),
                actionableTurnId = turnId,
                actionableShownAtMs = uptimeMs(),
            )
        }
        _inputResets.update { it + 1 }
        _speechTurns.tryEmit(SpeechTurnEvent(turnId, fromVoice = fromVoice))
        runTurn(turnId, text, history)
        return turnId
    }

    override fun currentSettings(): LauncherSettings = state.value.settings

    override fun speechFlowFor(turnId: Long): kotlinx.coroutines.flow.Flow<String>? {
        val ch = speechChannels[turnId] ?: return null
        return flow {
            try {
                for (delta in ch) emit(delta)
            } finally {
                speechChannels.remove(turnId, ch)
            }
        }
    }

    override fun visibleVoiceCard(): VisibleVoiceCard? {
        val l = local.value
        val turnId = l.actionableTurnId ?: return null
        val card = (l.thread.getOrNull(findAgentIndex(l.thread, turnId)) as? ThreadItem.AgentItem)?.card ?: return null
        return when (card) {
            is AgentCard.Confirm -> VisibleVoiceCard.Confirm(
                turnId = turnId,
                cardId = "confirm:$turnId:${card.id}",
                shownAtMs = card.shownAtMs,
                voiceConfirmable = card.voiceConfirmable,
            )
            is AgentCard.ChooseContact -> VisibleVoiceCard.Other(
                turnId = turnId,
                cardId = "contact:$turnId:${System.identityHashCode(card)}",
                shownAtMs = card.shownAtMs,
            )
            is AgentCard.NeedsPermission -> VisibleVoiceCard.Other(
                turnId = turnId,
                cardId = "perm-req:$turnId:${card.requestSeq}",
                shownAtMs = card.shownAtMs,
            )
            is AgentCard.Stream -> {
                if (!card.running) return null
                when (val tool = card.toolCard) {
                    is AgentCard.Confirm -> VisibleVoiceCard.Confirm(
                        turnId = turnId,
                        cardId = "stream-confirm:$turnId:${tool.id}",
                        shownAtMs = card.toolCardShownAtMs,
                        voiceConfirmable = tool.voiceConfirmable,
                    )
                    is AgentCard.ChooseContact -> VisibleVoiceCard.Other(
                        turnId = turnId,
                        cardId = "stream-contact:$turnId:${System.identityHashCode(tool)}",
                        shownAtMs = card.toolCardShownAtMs,
                    )
                    is AgentCard.NeedsPermission -> VisibleVoiceCard.Other(
                        turnId = turnId,
                        cardId = "stream-perm-req:$turnId:${tool.requestSeq}",
                        shownAtMs = card.toolCardShownAtMs,
                    )
                    else -> {
                        val prompt = card.permission?.takeIf { it.answer == null } ?: return null
                        VisibleVoiceCard.Permission(
                            turnId = turnId,
                            cardId = "perm:$turnId:${prompt.req.requestId}",
                            shownAtMs = prompt.shownAtMs,
                            risky = prompt.risky,
                        )
                    }
                }
            }
            else -> null
        }
    }

    override fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val visible = visibleVoiceCard() ?: return false
        if (visible.turnId != turnId || visible.cardId != expectedCardId) return false
        if (visible !is VisibleVoiceCard.Confirm || !visible.voiceConfirmable) return false
        if (uptimeMs() - visible.shownAtMs < PERMISSION_ARM_MS) return false
        if (agentCard(turnId) is AgentCard.Confirm) {
            speechChannels[turnId]?.close()
            speechChannels[turnId] = Channel(Channel.UNLIMITED)
            _speechTurns.tryEmit(SpeechTurnEvent(turnId, fromVoice = true))
        }
        onConfirm(turnId)
        return true
    }

    override fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val visible = visibleVoiceCard() ?: return false
        if (visible.turnId != turnId || visible.cardId != expectedCardId) return false
        if (uptimeMs() - visible.shownAtMs < PERMISSION_ARM_MS) return false
        onCancelCard(turnId)
        return true
    }

    override fun denyPermissionFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val visible = visibleVoiceCard() ?: return false
        if (visible.turnId != turnId || visible.cardId != expectedCardId) return false
        if (visible !is VisibleVoiceCard.Permission) return false
        if (uptimeMs() - visible.shownAtMs < PERMISSION_ARM_MS) return false
        onPermissionChoice(turnId, PermissionChoice.DENY)
        return true
    }

    override fun markMoreOnScreen(turnId: Long) {
        local.update { l ->
            val idx = findAgentIndex(l.thread, turnId)
            if (idx < 0) return@update l
            val item = l.thread[idx] as? ThreadItem.AgentItem ?: return@update l
            val updated = when (val c = item.card) {
                is AgentCard.Answer -> c.copy(moreOnScreen = true)
                is AgentCard.Stream -> c.copy(moreOnScreen = true)
                else -> return@update l
            }
            val nextThread = l.thread.toMutableList().apply { this[idx] = item.copy(card = updated) }
            l.copy(thread = nextThread)
        }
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
        launchTurnJob(turnId) {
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
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val confirm = card.toolCard as? AgentCard.Confirm ?: return
            if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            updateStream(turnId) { it.copy(toolCard = null) }
            pending.accepted?.complete(Unit)
            launchMcpToolJob(turnId, card.input, pending) {
                if (pending.reply.isCompleted || !isStreamOrWorking(turnId)) {
                    finishActiveTool(turnId, card.input)
                    return@launchMcpToolJob
                }
                val text = runMcpSteps(confirm.steps, fallback = confirm.lines.joinToString("\n"))
                completeActiveTool(turnId, card.input, pending, McpToolResult(text, isError = false))
            }
            return
        }
        val confirm = card as? AgentCard.Confirm ?: return
        if (uptimeMs() - confirm.shownAtMs < PERMISSION_ARM_MS) return
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(WORKING_TEXT), actionable = turnId)
        launchTurnJob(turnId) {
            val texts = toolExecutor.runAll(confirm.steps)
            val done = AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
            finishTurn(turnId, done)
        }
    }

    fun onPickContact(turnId: Long, option: ContactOption) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val choose = card.toolCard as? AgentCard.ChooseContact ?: return
            if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            updateStream(turnId) { it.copy(toolCard = null) }
            launchMcpToolJob(turnId, card.input, pending) {
                val chosen = toolExecutor.prepareChosen(choose.call, option)
                if (pending.reply.isCompleted || !isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, card.input, pending, McpToolResult(USER_CANCELLED, isError = true))
                    return@launchMcpToolJob
                }
                resolveMcpStep(turnId, card.input, pending, chosen)
            }
            return
        }
        val choose = card as? AgentCard.ChooseContact ?: return
        if (uptimeMs() - choose.shownAtMs < PERMISSION_ARM_MS) return
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(WORKING_TEXT), actionable = turnId)
        launchTurnJob(turnId) {
            val chosenStep = toolExecutor.prepareChosen(choose.call, option)
            val cardOut = resolveSteps(choose.input, choose.ready + chosenStep + choose.remaining, choose.cancelPrimary)
            finishTurn(turnId, cardOut)
        }
    }

    fun onPermissionResult(turnId: Long, granted: Boolean) {
        val l = local.value
        if (l.actionableTurnId != turnId) return
        val thread = l.thread
        val idx = findAgentIndex(thread, turnId)
        val card = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val perm = card.toolCard as? AgentCard.NeedsPermission ?: return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            updateStream(turnId) { it.copy(toolCard = null) }
            if (!granted) {
                completeActiveTool(turnId, card.input, pending, McpToolResult(perm.message, isError = true))
                return
            }
            launchMcpToolJob(turnId, card.input, pending) {
                val step = prepareMcpCall(pending.call)
                if (pending.reply.isCompleted || !isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, card.input, pending, McpToolResult(USER_CANCELLED, isError = true))
                    return@launchMcpToolJob
                }
                resolveMcpStep(turnId, card.input, pending, step)
            }
            return
        }
        val perm = card as? AgentCard.NeedsPermission ?: return
        if (!granted) {
            finishTurn(turnId, AgentCard.Fallback(perm.message, perm.input))
            return
        }
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(THINKING_TEXT), actionable = turnId)
        runTurn(turnId, perm.input, history)
    }

    /** Cancel on a pending card, or Stop on a running streamed turn. Only that turn is touched. */
    fun onCancelCard(turnId: Long) {
        val l = local.value
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (card.toolCard != null) {
                if (l.actionableTurnId != turnId) return
                if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
                toolJobs.remove(turnId)?.cancel()
                activeTools.remove(turnId)?.let {
                    it.onReplyDispose?.dispose()
                    it.reply.complete(McpToolResult(USER_CANCELLED, isError = true))
                }
                updateStream(turnId) { it.copy(toolCard = null) }
                advanceAfterTool(turnId, card.input)
            } else if (card.running) {
                stopTurns(listOf(turnId))
            }
            return
        }
        if (l.actionableTurnId != turnId) return
        if (!card.isPending() && card !is AgentCard.Working) return
        val shownAt = when (card) {
            is AgentCard.Confirm -> card.shownAtMs
            is AgentCard.ChooseContact -> card.shownAtMs
            is AgentCard.NeedsPermission -> card.shownAtMs
            else -> null
        }
        if (shownAt != null && uptimeMs() - shownAt < PERMISSION_ARM_MS) return
        stopWork(turnId)
        finishTurn(turnId, AgentCard.Status(CANCELLED_TEXT))
    }

    fun closeThread() {
        clearJobs()
        local.update { it.copy(thread = emptyList(), actionableTurnId = null, composerOpen = false) }
    }

    /** A tap on a permission card's Allow once / Always allow / Deny. */
    fun onPermissionChoice(turnId: Long, choice: PermissionChoice) {
        val stream = streamCard(turnId) ?: return
        if (!stream.running || stream.toolCard != null) return
        val prompt = stream.permission ?: return
        if (prompt.answer != null) return
        // A tap right as the prompt appears (or the next one slides in) was aimed at something else.
        val now = uptimeMs()
        if (now - prompt.shownAtMs < PERMISSION_ARM_MS) return
        val (optionId, rememberKey, answer) = when (choice) {
            PermissionChoice.ONCE -> Triple(prompt.allowOnceId ?: return, null, "Allowed once")
            PermissionChoice.ALWAYS -> {
                val key = prompt.alwaysKey ?: return
                if (prompt.allowOnceId == null) return
                Triple(prompt.allowOnceId, key, "Always allowed ${prompt.alwaysLabel ?: key}")
            }
            PermissionChoice.DENY -> Triple(prompt.denyId, null, "Denied")
        }
        updateStream(turnId) { s ->
            s.copy(permissions = s.permissions.map { p -> if (p === prompt) p.copy(answer = answer) else p })
        }
        viewModelScope.launch { engine.answerPermission(turnId, prompt.req, optionId, rememberKey) }
        val updated = streamCard(turnId)
        if (updated != null && updated.permissions.none { it.answer == null } && updated.toolCard == null) {
            processNextTool(turnId, updated.input)
        }
    }

    /** Re-runs a failed streamed turn with the same input, in the same card. */
    fun onRetry(turnId: Long) {
        val stream = streamCard(turnId) ?: return
        if (stream.running || stream.failed?.retryable != true) return
        val thread = local.value.thread
        val idx = findAgentIndex(thread, turnId)
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd)).takeLast(HISTORY_LIMIT)
        supersedeInFlight()
        setAgentCard(turnId, AgentCard.Working(THINKING_TEXT), actionable = turnId)
        runTurn(turnId, stream.input, history)
    }

    private val _openPhoneBrainSettings = Channel<Unit>(Channel.CONFLATED)

    /** Opens Settings scrolled to Phone brain (the download card's button and the agent bar chip). */
    val openPhoneBrainSettings: Flow<Unit> = _openPhoneBrainSettings.receiveAsFlow()

    fun onOpenPhoneBrainSettings() {
        _openPhoneBrainSettings.trySend(Unit)
    }

    fun onFailureAction(action: TurnAction) {
        when (action) {
            TurnAction.OPEN_PHONE_BRAIN_SETTINGS -> onOpenPhoneBrainSettings()
        }
    }

    /** The brain chip; saved to settings and used from the next turn on. */
    fun selectBrain(brain: Brain) {
        viewModelScope.launch { settingsRepository.setBrain(brain) }
    }

    fun onAskGemini() {
        systemActions.askGemini()
    }

    fun onSendToClaude(text: String = ((local.value.thread.lastOrNull() as? ThreadItem.AgentItem)?.card as? AgentCard.Fallback)?.input ?: local.value.query) {
        systemActions.sendToClaude(text)
    }

    /** Runs [input] through the engine and folds its events into this turn's card. */
    private fun runTurn(turnId: Long, input: String, history: List<ChatTurn>) {
        clearMarkdownState(turnId)
        engineTurns += turnId
        launchTurnJob(turnId) {
            try {
                val brain = settingsRepository.settings.first().brain
                engine.run(turnId, input, brain, history).collect { ev -> onTurnEvent(turnId, input, ev) }
            } finally {
                // Not if a retry already replaced this turn's job.
                val current = turnJobs[turnId]
                if (current == null || current === coroutineContext[Job]) engineTurns -= turnId
            }
        }
    }

    /** Replaces this turn's job. LAZY so the map holds it before the body runs (Main.immediate). */
    private fun launchTurnJob(turnId: Long, block: suspend CoroutineScope.() -> Unit) {
        turnJobs.remove(turnId)?.cancel()
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                if (turnJobs[turnId] === coroutineContext[Job]) turnJobs.remove(turnId)
            }
        }
        turnJobs[turnId] = job
        job.start()
    }

    private suspend fun onTurnEvent(turnId: Long, input: String, ev: TurnEvent) {
        val card = agentCard(turnId) ?: return
        // A stopped, failed or finished card ignores late events (a cancelled turn may still stream a bit).
        val live = card is AgentCard.Working || (card is AgentCard.Stream && card.running)
        if (!live) return
        when (ev) {
            is TurnEvent.LocalOutcome -> {
                clearMarkdownState(turnId)
                val resolved = resolveOutcome(input, ev.outcome)
                val now = agentCard(turnId)
                if (now is AgentCard.Working || (now is AgentCard.Stream && now.running)) finishTurn(turnId, resolved)
            }
            is TurnEvent.Status -> when {
                ev.text == STOPPED_TEXT -> markStopped(turnId)
                card is AgentCard.Stream -> updateStream(turnId) { it.copy(status = ev.text) }
                else -> setAgentCard(turnId, AgentCard.Working(ev.text))
            }
            is TurnEvent.TextDelta -> {
                if (ev.text.isNotEmpty()) {
                    speechChannels[turnId]?.trySend(ev.text)
                    textBuffers.getOrPut(turnId) { StringBuilder() }.append(ev.text)
                    scheduleMarkdownParse(turnId, input)
                } else if (card is AgentCard.Working) {
                    updateStream(turnId, input) { it }
                }
            }
            is TurnEvent.Thought -> updateStream(turnId, input) { it.copy(thoughts = it.thoughts + ev.text) }
            is TurnEvent.Progress -> updateStream(turnId, input) { s ->
                val row = ProgressRow(ev.id, ev.title, ev.status)
                val at = s.progress.indexOfFirst { it.id == ev.id }
                s.copy(progress = if (at < 0) s.progress + row else s.progress.toMutableList().apply { this[at] = row })
            }
            is TurnEvent.Media -> withContext(io) { chatMediaOf(ev.block) }?.let { item ->
                updateStream(turnId, input) { s ->
                    if (item is ChatMedia.File && s.media.any {
                            it is ChatMedia.File && normalizedPathKey(it.model.path) == normalizedPathKey(item.model.path)
                        }
                    ) {
                        s
                    } else {
                        s.copy(media = s.media + item)
                    }
                }
            }
            is TurnEvent.Permission -> {
                // Queue it: the agent waits on every request, so none may be dropped.
                updateStream(turnId, input) { s ->
                    s.copy(permissions = s.permissions + permissionPromptOf(ev))
                }
                if (streamCard(turnId)?.toolCard == null) setActionable(turnId)
            }
            is TurnEvent.ToolRequest -> {
                val pending = PendingTool(ev.call, ev.reply, requireConfirm = ev.requireConfirm, accepted = ev.accepted)
                pending.onReplyDispose = ev.reply.invokeOnCompletion {
                    viewModelScope.launch {
                        if (activeTools[turnId] === pending) {
                            toolJobs.remove(turnId)?.cancel()
                            finishActiveTool(turnId, input)
                        } else if (toolQueues[turnId]?.remove(pending) == true) {
                            if (toolQueues[turnId]?.isEmpty() == true) toolQueues.remove(turnId)
                            updateToolQueueCount(turnId)
                        }
                    }
                }
                toolQueues.getOrPut(turnId) { ArrayDeque() }.addLast(pending)
                val waitingOnPerm = (card as? AgentCard.Stream)?.permissions?.any { it.answer == null } == true
                if (activeTools.containsKey(turnId) || waitingOnPerm) {
                    updateToolQueueCount(turnId)
                } else {
                    processNextTool(turnId, input)
                }
            }
            is TurnEvent.Done -> {
                cancelTurnTools(turnId)
                val alreadyParsed = parsedTextByTurn[turnId]
                val bufferedText = textBuffers[turnId]?.toString()
                cancelMarkdownParse(turnId)
                val finalText = bufferedText ?: (card as? AgentCard.Stream)?.text.orEmpty()
                if (card is AgentCard.Working && finalText.isEmpty()) {
                    textBuffers.remove(turnId)
                    finishTurn(turnId, AgentCard.Status(NO_REPLY_TEXT))
                } else {
                    val stream = card as? AgentCard.Stream
                    val finalBlocks = resolveFinalBlocks(finalText, alreadyParsed, stream?.blocks)
                    val textFiles = withContext(io) { extractFileCardsFromText(finalText) }
                    textBuffers.remove(turnId)
                    updateStream(turnId, input) { s ->
                        if (!s.running) return@updateStream s
                        val existingPaths = s.media.mapNotNull {
                            (it as? ChatMedia.File)?.model?.path?.let(::normalizedPathKey)
                        }.toSet()
                        val appended = textFiles
                            .filter { normalizedPathKey(it.path) !in existingPaths }
                            .map { ChatMedia.File(it) }
                        s.copy(
                            text = finalText,
                            blocks = finalBlocks,
                            running = false,
                            status = null,
                            toolCard = null,
                            queuedTools = 0,
                            media = s.media + appended,
                        )
                    }
                    clearActionable(turnId)
                    speechChannels[turnId]?.close()
                }
            }
            is TurnEvent.Failed -> {
                cancelTurnTools(turnId)
                val alreadyParsed = parsedTextByTurn[turnId]
                val bufferedText = textBuffers[turnId]?.toString()
                cancelMarkdownParse(turnId)
                val stream = card as? AgentCard.Stream
                val finalText = bufferedText ?: stream?.text.orEmpty()
                val finalBlocks = resolveFinalBlocks(finalText, alreadyParsed, stream?.blocks)
                textBuffers.remove(turnId)
                if (finalText.isEmpty()) speechChannels[turnId]?.trySend(ev.message)
                speechChannels[turnId]?.close()
                updateStream(turnId, input) {
                    if (!it.running) return@updateStream it
                    it.copy(
                        text = finalText,
                        blocks = finalBlocks,
                        running = false,
                        status = null,
                        toolCard = null,
                        queuedTools = 0,
                        failed = AgentCard.Stream.Failure(ev.message, ev.retryable, ev.action),
                    )
                }
                clearActionable(turnId)
            }
        }
    }

    private fun agentCard(turnId: Long): AgentCard? {
        val thread = local.value.thread
        return (thread.getOrNull(findAgentIndex(thread, turnId)) as? ThreadItem.AgentItem)?.card
    }

    private fun streamCard(turnId: Long): AgentCard.Stream? = agentCard(turnId) as? AgentCard.Stream

    private sealed interface VisiblePrompt {
        class Tool(val card: AgentCard) : VisiblePrompt {
            override fun equals(other: Any?): Boolean = other is Tool && card === other.card
            override fun hashCode(): Int = System.identityHashCode(card)
        }
        data class Permission(val requestId: JsonElement) : VisiblePrompt
    }

    private fun visiblePromptOf(stream: AgentCard.Stream): VisiblePrompt? = when {
        !stream.running -> null
        stream.toolCard != null -> VisiblePrompt.Tool(stream.toolCard)
        else -> stream.permissions.firstOrNull { it.answer == null }?.let { VisiblePrompt.Permission(it.req.requestId) }
    }

    private fun stampVisible(prev: AgentCard.Stream, next: AgentCard.Stream): AgentCard.Stream {
        val prevVisible = visiblePromptOf(prev)
        val nextVisible = visiblePromptOf(next)
        if (prevVisible == nextVisible) return next
        val now = uptimeMs()
        return when (nextVisible) {
            is VisiblePrompt.Tool -> next.copy(toolCardShownAtMs = now)
            is VisiblePrompt.Permission -> {
                var stamped = false
                next.copy(
                    permissions = next.permissions.map { p ->
                        if (!stamped && p.answer == null && p.req.requestId == nextVisible.requestId) {
                            stamped = true
                            p.copy(shownAtMs = now)
                        } else {
                            p
                        }
                    },
                )
            }
            null -> next
        }
    }

    /** Applies [change] to the turn's stream card; a Working card becomes a stream first when [input] is given. */
    private fun updateStream(turnId: Long, input: String? = null, change: (AgentCard.Stream) -> AgentCard.Stream) {
        val current = when (val c = agentCard(turnId)) {
            is AgentCard.Stream -> c
            is AgentCard.Working -> AgentCard.Stream(input ?: return)
            else -> return
        }
        setAgentCard(turnId, stampVisible(current, change(current)))
    }

    private fun setActionable(turnId: Long) {
        local.update { it.copy(actionableTurnId = turnId) }
    }

    private fun clearActionable(turnId: Long) {
        local.update { if (it.actionableTurnId == turnId) it.copy(actionableTurnId = null) else it }
    }

    private suspend fun resolveFinalBlocks(
        finalText: String,
        alreadyParsed: String?,
        cached: MdBlockList?,
    ): MdBlockList = when {
        finalText.isEmpty() -> MdBlockList()
        alreadyParsed == finalText -> cached ?: MdBlockList()
        else -> MdBlockList(withContext(compute) { parseMarkdown(finalText) })
    }

    private fun scheduleMarkdownParse(turnId: Long, input: String) {
        if (parseJobs[turnId]?.isActive == true) return
        parseJobs[turnId] = viewModelScope.launch {
            try {
                while (true) {
                    if (!isStreamOrWorking(turnId)) break
                    val buffered = textBuffers[turnId]?.toString().orEmpty()
                    if (buffered == parsedTextByTurn[turnId]) break
                    val waitMs = lastParseAtMs[turnId]?.let { last ->
                        (MARKDOWN_THROTTLE_MS - (uptimeMs() - last)).coerceAtLeast(0L)
                    } ?: 0L
                    if (waitMs > 0L) delay(waitMs)
                    if (!isStreamOrWorking(turnId)) break
                    val toParse = textBuffers[turnId]?.toString().orEmpty()
                    if (toParse.isEmpty()) {
                        parsedTextByTurn[turnId] = ""
                        break
                    }
                    if (toParse == parsedTextByTurn[turnId]) break
                    val blocks = MdBlockList(withContext(compute) { parseMarkdown(toParse) })
                    if (!isStreamOrWorking(turnId)) break
                    lastParseAtMs[turnId] = uptimeMs()
                    parsedTextByTurn[turnId] = toParse
                    updateStream(turnId, input) { it.copy(text = toParse, blocks = blocks) }
                }
            } finally {
                if (parseJobs[turnId] === coroutineContext[Job]) parseJobs.remove(turnId)
            }
        }
    }

    private fun cancelMarkdownParse(turnId: Long) {
        parseJobs.remove(turnId)?.cancel()
        lastParseAtMs.remove(turnId)
        parsedTextByTurn.remove(turnId)
    }

    private fun clearMarkdownState(turnId: Long) {
        cancelMarkdownParse(turnId)
        textBuffers.remove(turnId)
    }

    /** Marks a running card stopped: Working shows "Stopped"; a stream keeps its text with status "Stopped". */
    private fun markStopped(turnId: Long) {
        cancelTurnTools(turnId)
        speechChannels[turnId]?.close()
        val alreadyParsed = parsedTextByTurn[turnId]
        val buffered = textBuffers.remove(turnId)?.toString()
        cancelMarkdownParse(turnId)
        when (val c = agentCard(turnId)) {
            is AgentCard.Working -> {
                if (buffered.isNullOrEmpty()) {
                    setAgentCard(turnId, AgentCard.Status(STOPPED_TEXT))
                } else {
                    val userInput = (local.value.thread.firstOrNull {
                        it is ThreadItem.UserMsg && it.turnId == turnId
                    } as? ThreadItem.UserMsg)?.text.orEmpty()
                    setAgentCard(
                        turnId,
                        AgentCard.Stream(
                            input = userInput,
                            text = buffered,
                            blocks = MdBlockList(),
                            running = false,
                            status = STOPPED_TEXT,
                        ),
                    )
                }
            }
            is AgentCard.Stream -> if (c.running) {
                val finalText = buffered ?: c.text
                // Never leave stale prefix blocks hiding unparsed trailing text when stopped mid-throttle.
                val finalBlocks = if (alreadyParsed == finalText) c.blocks else MdBlockList()
                val prompts = c.permissions.map { p -> if (p.answer == null) p.copy(answer = CANCELLED_TEXT) else p }
                setAgentCard(
                    turnId,
                    c.copy(
                        text = finalText,
                        blocks = finalBlocks,
                        running = false,
                        status = STOPPED_TEXT,
                        permissions = prompts,
                        toolCard = null,
                        queuedTools = 0,
                    ),
                )
            }
            else -> return
        }
        clearActionable(turnId)
    }

    /** Stops these turns' cards now and their work: engine turns via cancel(), others by cancelling the job. */
    private fun stopTurns(turnIds: List<Long>) {
        turnIds.forEach { markStopped(it) }
        turnIds.forEach { stopWork(it) }
    }

    private fun stopWork(turnId: Long) {
        cancelTurnTools(turnId)
        if (turnId !in engineTurns) {
            turnJobs.remove(turnId)?.cancel()
            return
        }
        cancelEngineTurns(listOf(turnId))
    }

    private fun isStreamOrWorking(turnId: Long): Boolean {
        val c = agentCard(turnId) ?: return false
        return c is AgentCard.Working || (c is AgentCard.Stream && c.running)
    }

    private fun processNextTool(turnId: Long, input: String) {
        if (activeTools.containsKey(turnId)) return
        val stream = streamCard(turnId)
        if (stream != null && stream.permissions.any { it.answer == null }) return
        val queue = toolQueues[turnId] ?: return
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (next.reply.isCompleted) {
                next.onReplyDispose?.dispose()
                next.onReplyDispose = null
                continue
            }
            activeTools[turnId] = next
            updateToolQueueCount(turnId)
            launchMcpToolJob(turnId, input, next) {
                val step = prepareMcpCall(next.call)
                if (next.reply.isCompleted || !isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, input, next, McpToolResult(USER_CANCELLED, isError = true))
                    return@launchMcpToolJob
                }
                resolveMcpStep(turnId, input, next, step)
            }
            return
        }
        toolQueues.remove(turnId)
    }

    private suspend fun prepareMcpCall(call: ToolCall): PreparedStep =
        toolExecutor.prepare(listOf(call), clock()).firstOrNull() ?: PreparedStep.Unavailable("Can't do that")

    private suspend fun resolveMcpStep(
        turnId: Long,
        input: String,
        pending: PendingTool,
        step: PreparedStep,
    ) {
        when (step) {
            is PreparedStep.Unavailable -> {
                if (step.permission != null) {
                    val perm = AgentCard.NeedsPermission(
                        permission = step.permission,
                        message = step.message,
                        input = input,
                        requestSeq = ++permissionRequestSeq,
                    )
                    showToolCard(turnId, input, perm)
                } else {
                    completeActiveTool(turnId, input, pending, McpToolResult(step.message, isError = true))
                }
            }
            is PreparedStep.ChooseContact -> {
                showToolCard(turnId, input, AgentCard.ChooseContact(step.call, step.options, input = input))
            }
            is PreparedStep.Ready -> {
                val cancelPrimary = pending.call.tool in AGENT_CONFIRM_TOOLS || pending.requireConfirm
                val needsConfirm = step.needsConfirm || cancelPrimary
                if (needsConfirm) {
                    showToolCard(
                        turnId,
                        input,
                        AgentCard.Confirm(
                            listOf(step.description),
                            listOf(step),
                            cancelPrimary = cancelPrimary,
                            // Always-confirm and phone-brain-forced (requireConfirm) cards need a tap, never a spoken yes.
                            voiceConfirmable = !cancelPrimary,
                            id = ++cardSeq,
                        ),
                    )
                } else if (pending.reply.isCompleted) {
                    finishActiveTool(turnId, input)
                } else {
                    val text = runMcpSteps(listOf(step), fallback = step.description)
                    if (pending.call.tool == "find_files") attachFileCards(turnId, input, text)
                    completeActiveTool(turnId, input, pending, McpToolResult(text, isError = false))
                }
            }
        }
    }

    /** Shared-storage paths in a find_files result show as file cards on the turn (Android/ excluded). */
    private suspend fun attachFileCards(turnId: Long, input: String, text: String) {
        val files = withContext(io) {
            val root = sharedRoot()
            extractFileCardsFromText(text).filter { gateSharedFile(it.path, root) != null }
        }
        if (files.isEmpty()) return
        updateStream(turnId, input) { s ->
            val have = s.media.mapNotNull { (it as? ChatMedia.File)?.model?.path?.let(::normalizedPathKey) }.toSet()
            s.copy(media = s.media + files.filter { normalizedPathKey(it.path) !in have }.map { ChatMedia.File(it) })
        }
    }

    private fun showToolCard(turnId: Long, input: String, card: AgentCard) {
        val queued = toolQueues[turnId]?.size ?: 0
        updateStream(turnId, input) { it.copy(toolCard = card, queuedTools = queued) }
        setActionable(turnId)
    }

    private fun updateToolQueueCount(turnId: Long) {
        val queued = toolQueues[turnId]?.size ?: 0
        if (streamCard(turnId) != null) {
            updateStream(turnId) { it.copy(queuedTools = queued) }
        }
    }

    private suspend fun runMcpSteps(steps: List<PreparedStep.Ready>, fallback: String): String {
        val texts = toolExecutor.runAll(steps)
        return texts.filter { it.isNotBlank() }.joinToString("\n").ifBlank { fallback }
    }

    private fun launchMcpToolJob(
        turnId: Long,
        input: String,
        pending: PendingTool,
        block: suspend () -> Unit,
    ) {
        toolJobs.remove(turnId)?.cancel()
        toolJobs[turnId] = viewModelScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                pending.onReplyDispose?.dispose()
                pending.onReplyDispose = null
                pending.reply.complete(McpToolResult(USER_CANCELLED, isError = true))
                throw e
            } catch (_: Throwable) {
                completeActiveTool(turnId, input, pending, McpToolResult(TOOL_FAILED_TEXT, isError = true))
            }
        }
    }

    private fun completeActiveTool(
        turnId: Long,
        input: String,
        pending: PendingTool,
        result: McpToolResult,
    ) {
        pending.onReplyDispose?.dispose()
        pending.onReplyDispose = null
        pending.reply.complete(result)
        if (activeTools[turnId] === pending) {
            finishActiveTool(turnId, input)
        }
    }

    private fun finishActiveTool(turnId: Long, input: String) {
        activeTools.remove(turnId)?.let {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
        }
        updateStream(turnId) { it.copy(toolCard = null) }
        advanceAfterTool(turnId, input)
    }

    private fun advanceAfterTool(turnId: Long, input: String) {
        updateToolQueueCount(turnId)
        val stream = streamCard(turnId)
        if (stream != null && stream.running && stream.permissions.any { it.answer == null }) {
            setActionable(turnId)
            return
        }
        if (!toolQueues[turnId].isNullOrEmpty()) {
            processNextTool(turnId, input)
            return
        }
        clearActionable(turnId)
    }

    private fun cancelTurnTools(turnId: Long) {
        toolJobs.remove(turnId)?.cancel()
        activeTools.remove(turnId)?.let {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
            it.reply.complete(McpToolResult(USER_CANCELLED, isError = true))
        }
        toolQueues.remove(turnId)?.forEach {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
            it.reply.complete(McpToolResult(USER_CANCELLED, isError = true))
        }
    }

    /**
     * Keeps collecting after cancel(): the engine ends the flow once the agent confirms, so late output
     * can't leak into the next turn (the card already ignores it). Pending permissions are answered
     * "cancelled" first. If a flow still hasn't ended after [STOP_BACKSTOP_MS], its collector is dropped.
     */
    private fun cancelEngineTurns(
        turnIds: List<Long>,
        pending: List<Pair<Long, AcpEvent.PermissionRequest>> = emptyList(),
    ) {
        val jobs = turnIds.associateWith { turnJobs[it] }
        viewModelScope.launch {
            for ((turnId, req) in pending) engine.answerPermission(turnId, req, null, null)
            for (turnId in turnIds) engine.cancel(turnId)
            delay(STOP_BACKSTOP_MS)
            for ((turnId, job) in jobs) {
                if (job != null && turnJobs[turnId] === job) turnJobs.remove(turnId)?.cancel()
            }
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
        is AgentOutcome.Actions -> resolveSteps(
            input,
            toolExecutor.prepare(outcome.calls, clock()),
            cancelPrimary = outcome.calls.any { it.tool in AGENT_CONFIRM_TOOLS },
        )
    }

    private suspend fun resolveSteps(
        input: String,
        steps: List<PreparedStep>,
        cancelPrimary: Boolean = false,
    ): AgentCard {
        val unavailPerm = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull { it.permission != null }
        if (unavailPerm != null) {
            return AgentCard.NeedsPermission(
                permission = unavailPerm.permission!!,
                message = unavailPerm.message,
                input = input,
                requestSeq = ++permissionRequestSeq,
            )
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
            return AgentCard.ChooseContact(
                choose.call,
                choose.options,
                ready,
                remaining,
                input,
                cancelPrimary = cancelPrimary || choose.call.tool in AGENT_CONFIRM_TOOLS,
            )
        }
        val ready = steps.filterIsInstance<PreparedStep.Ready>()
        if (ready.any { it.needsConfirm }) {
            return AgentCard.Confirm(ready.map { it.description }, ready, cancelPrimary = cancelPrimary, id = ++cardSeq)
        }
        val texts = toolExecutor.runAll(ready)
        return AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
    }

    /** A new message (or retry/ask-cloud) stops every running turn; their cards show "Stopped". */
    private fun supersedeInFlight() {
        val running = local.value.thread.mapNotNull { item ->
            val card = (item as? ThreadItem.AgentItem)?.card
            item.turnId.takeIf { card is AgentCard.Working || (card is AgentCard.Stream && card.running) }
        }
        stopTurns(running)
    }

    private fun finishTurn(turnId: Long, card: AgentCard) {
        clearMarkdownState(turnId)
        val spoken = when (card) {
            is AgentCard.Answer -> card.text
            is AgentCard.Done -> card.text
            // A tap-only card says so, rather than inviting a spoken "yes" it would refuse.
            is AgentCard.Confirm -> (if (card.voiceConfirmable) "Confirm: " else "Tap to confirm: ") +
                card.lines.joinToString(", ")
            is AgentCard.Fallback -> card.message
            else -> null
        }
        if (!spoken.isNullOrBlank()) speechChannels[turnId]?.trySend(spoken)
        speechChannels[turnId]?.close()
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
        val shown = stampShown(card, uptimeMs())
        local.update { l ->
            val idx = findAgentIndex(l.thread, turnId)
            if (idx < 0) return@update l
            val nextThread = l.thread.toMutableList().apply {
                this[idx] = ThreadItem.AgentItem(turnId, shown)
            }
            val nextActionable = when {
                actionable != null -> actionable
                clearActionableIfTerminal && l.actionableTurnId == turnId -> null
                else -> l.actionableTurnId
            }
            val nextShownAt = if (actionable != null && shown !is AgentCard.Stream) uptimeMs() else l.actionableShownAtMs
            l.copy(thread = nextThread, actionableTurnId = nextActionable, actionableShownAtMs = nextShownAt)
        }
        if (turnId in engineTurns) {
            engine.setToolAwaitingApproval(turnId, shown is AgentCard.Stream && shown.running && shown.toolCard != null)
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

    /**
     * The thread is going away: pending agent permissions are answered "cancelled" (so the agent never
     * hangs), running engine turns are cancelled, and other work is dropped.
     */
    private fun clearJobs() {
        for (turnId in (activeTools.keys + toolQueues.keys + toolJobs.keys).toSet()) {
            cancelTurnTools(turnId)
        }
        val pending = local.value.thread.flatMap { item ->
            val stream = (item as? ThreadItem.AgentItem)?.card as? AgentCard.Stream ?: return@flatMap emptyList()
            if (!stream.running) return@flatMap emptyList()
            stream.permissions.filter { it.answer == null }.map { item.turnId to it.req }
        }
        val running = engineTurns.toList()
        if (pending.isNotEmpty() || running.isNotEmpty()) cancelEngineTurns(running, pending)
        for (turnId in turnJobs.keys.toList()) {
            if (turnId !in engineTurns) turnJobs.remove(turnId)?.cancel()
        }
        dismissJobs.values.forEach { it.cancel() }
        dismissJobs.clear()
        parseJobs.values.forEach { it.cancel() }
        parseJobs.clear()
        lastParseAtMs.clear()
        parsedTextByTurn.clear()
        textBuffers.clear()
        speechChannels.values.forEach { it.close() }
        speechChannels.clear()
    }

    override fun onCleared() {
        super.onCleared()
        for (turnId in (activeTools.keys + toolQueues.keys + toolJobs.keys).toSet()) {
            cancelTurnTools(turnId)
        }
        parseJobs.values.forEach { it.cancel() }
        parseJobs.clear()
        lastParseAtMs.clear()
        parsedTextByTurn.clear()
        textBuffers.clear()
        speechChannels.values.forEach { it.close() }
        speechChannels.clear()
    }

    private fun AgentCard.isPending(): Boolean =
        this is AgentCard.Confirm || this is AgentCard.ChooseContact || this is AgentCard.NeedsPermission

    private fun cloudWorkingLabel(cloudName: String?): String = when (cloudName) {
        "Claude" -> "Asking Claude…"
        "Gemini" -> "Asking Gemini (cloud)…"
        else -> WORKING_TEXT
    }

    private fun historyFrom(items: List<ThreadItem>): List<ChatTurn> = items.mapNotNull { item ->
        when (item) {
            is ThreadItem.UserMsg -> ChatTurn(fromUser = true, text = item.text)
            is ThreadItem.AgentItem -> when (val c = item.card) {
                is AgentCard.Answer -> ChatTurn(fromUser = false, text = c.text)
                is AgentCard.Done -> ChatTurn(fromUser = false, text = c.text)
                is AgentCard.Stream -> c.text.takeIf { !c.running && it.isNotBlank() }?.let { ChatTurn(fromUser = false, text = it) }
                else -> null
            }
        }
    }

    private fun workingLabel(source: Source): String? = when (source) {
        Source.NANO -> "Thinking…"
        Source.CLOUD_CLAUDE -> "Asking Claude…"
        Source.CLOUD_GEMINI -> "Asking Gemini (cloud)…"
        Source.AGY -> "Asking agy…"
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

    /**
     * Home: clears query, drawer, chip and menu. Only Home pressed while already on the home screen
     * with no turn running also clears the thread; returning from another app (or a running turn)
     * keeps it, and a running turn is never cancelled here (final-review I1).
     */
    fun onHomePressed(alreadyHome: Boolean = true) {
        val clear = alreadyHome && !hasActiveTurn()
        if (clear) clearJobs()
        reset(clearThread = clear)
    }

    /** Launching an app never cancels a running turn; the thread is kept while one runs. */
    fun openApp(app: AppEntry) {
        appActions.launch(app)
        viewModelScope.launch { launchStats.record(app.id) }
        val clear = !hasActiveTurn()
        if (clear) clearJobs()
        reset(clearThread = clear)
    }

    /** A card is still working (spinner or streaming); a stopped turn winding down doesn't count. */
    private fun hasActiveTurn(): Boolean =
        local.value.thread.any { item ->
            val card = (item as? ThreadItem.AgentItem)?.card
            card is AgentCard.Working || (card is AgentCard.Stream && card.running)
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

    /** Re-stamps visible tap guards on resume so cards cannot pre-arm while in the background. */
    fun onResumed() {
        val now = uptimeMs()
        local.update { l ->
            var changed = false
            val nextThread = l.thread.map { item ->
                val card = (item as? ThreadItem.AgentItem)?.card
                if (card is AgentCard.Confirm || card is AgentCard.ChooseContact || card is AgentCard.NeedsPermission) {
                    changed = true
                    return@map item.copy(card = stampShown(card, now))
                }
                val stream = card as? AgentCard.Stream
                if (stream == null || !stream.running) return@map item
                val restamped = restampGuards(stream, now)
                if (restamped === stream) item
                else {
                    changed = true
                    item.copy(card = restamped)
                }
            }
            val restampActionable = l.actionableTurnId != null && l.actionableShownAtMs != now
            if (changed || restampActionable) {
                l.copy(thread = nextThread, actionableShownAtMs = if (l.actionableTurnId != null) now else l.actionableShownAtMs)
            } else {
                l
            }
        }
    }

    /** Standalone Confirm / ChooseContact / NeedsPermission cards start their tap guard when shown. */
    private fun stampShown(card: AgentCard, now: Long): AgentCard = when (card) {
        is AgentCard.Confirm -> card.copy(shownAtMs = now)
        is AgentCard.ChooseContact -> card.copy(shownAtMs = now)
        is AgentCard.NeedsPermission -> card.copy(shownAtMs = now)
        else -> card
    }

    private fun restampGuards(stream: AgentCard.Stream, now: Long): AgentCard.Stream {
        var next = stream
        if (next.toolCard != null) next = next.copy(toolCardShownAtMs = now)
        val firstUnanswered = next.permissions.indexOfFirst { it.answer == null }
        if (firstUnanswered >= 0) {
            next = next.copy(
                permissions = next.permissions.mapIndexed { idx, p ->
                    if (idx == firstUnanswered) p.copy(shownAtMs = now) else p
                },
            )
        }
        return next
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
        private const val SPEECH_CHANNEL_LIMIT = 8
        private const val DONE_DISMISS_MS = 3_000L
        private const val THINKING_TEXT = "Thinking…"
        private const val WORKING_TEXT = "Working…"
        private const val STOPPED_TEXT = "Stopped"
        private const val CANCELLED_TEXT = "Cancelled"
        private const val USER_CANCELLED = "User cancelled"
        private const val TOOL_FAILED_TEXT = "Something went wrong"
        private const val NO_REPLY_TEXT = "No reply"
        private val AGENT_CONFIRM_TOOLS = setOf("call", "message", "delete_note", "toggle")

        /** After cancel(), give the engine this long to end the flow before dropping the collector. */
        private const val STOP_BACKSTOP_MS = 5_000L

        /** At most 10 markdown re-parses per second while streaming. */
        internal const val MARKDOWN_THROTTLE_MS = 100L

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
                    engine = AppGraph.turnEngine,
                    relayHealth = AppGraph.relayManager.health,
                    phoneBrainMissing = AppGraph.phoneBrainMissing,
                ) as T
        }
    }
}
