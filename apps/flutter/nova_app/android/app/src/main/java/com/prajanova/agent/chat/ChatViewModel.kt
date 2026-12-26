package com.prajanova.agent.chat

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.platform.attach.AttachResult
import com.prajanova.agent.platform.attach.Attachment
import com.prajanova.agent.platform.attach.AttachmentTurn
import com.prajanova.agent.platform.attach.Attachments
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.SettingsRepository
import com.prajanova.agent.core.Skill
import com.prajanova.agent.core.SkillCatalog
import com.prajanova.agent.voice.Markdown
import com.prajanova.agent.voice.MdBlock
import com.prajanova.agent.voice.MdBlockList
import com.prajanova.agent.voice.SpeechTurnEvent
import com.prajanova.agent.voice.VisibleVoiceCard
import com.prajanova.agent.voice.VoiceChatHost
import com.prajanova.agent.voice.permissionClockMs
import java.time.LocalDateTime
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.prajanova.agent.core.ChatEntity
import uniffi.nova_ffi.ReplyStats
import uniffi.nova_ffi.TurnSource

class ChatViewModel(
    private val settingsRepository: SettingsRepository,
    private val toolExecutor: StepExecutor,
    private val engine: TurnEngine,
    private val clock: () -> LocalDateTime = { LocalDateTime.now() },
    /** Search, derivation, and markdown parsing run here, never on the main thread. */
    private val compute: CoroutineDispatcher = Dispatchers.Default,
    /** Filesystem path canonicalization runs here, never on the main thread. */
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val uptimeMs: () -> Long = ::permissionClockMs,
    private val parseMarkdown: (String) -> List<MdBlock> = Markdown::parse,
    /** True while the phone brain's model is neither downloaded nor downloading. */
    phoneBrainMissing: Flow<Boolean> = flowOf(false),
    /** Switches to the smallest built-in model from a memory-refusal failure card. */
    private val useDefaultModel: suspend () -> Unit = {},
    private val attachments: Attachments? = null,
    private val chatStore: ChatStore? = null,
    /** The always-allow label for a call nova-policy lets the user save with ✓✓, else null. */
    private val alwaysLabelFor: (com.prajanova.agent.core.ToolCall) -> String? = { null },
    /** The digest for a finished catch-up notifications call ("what did I miss"), else empty. Runs on [io]. */
    private val digestFor: (com.prajanova.agent.core.ToolCall) -> List<com.prajanova.agent.host.apptools.notifications.DigestSection> = { emptyList() },
    /** The loaded skill catalog, used to resolve the chat's picked skill id. */
    private val skills: SkillCatalog = SkillCatalog.EMPTY,
) : ViewModel(), VoiceChatHost {

    /** What a turn answers from; kept so a retry reads the same file. */
    private class FromAttachment(val attachment: Attachment, val isNew: Boolean)

    private val attachmentTurns = mutableMapOf<Long, FromAttachment>()
    private var attachJob: Job? = null
    private var openChatJob: Job? = null

    private val chat = ChatThread(viewModelScope, uptimeMs) { turnId, shown ->
        if (turnId in engineTurns) {
            engine.setToolAwaitingApproval(turnId, shown is AgentCard.Stream && shown.running && shown.toolCard != null)
        }
    }

    private val local = chat.local
    private var nextTurnId = 1L

    private val voice = HomeVoiceHost(chat, uptimeMs, confirm = ::onConfirm, cancel = ::onCancelCard)
    override val speechTurns: Flow<SpeechTurnEvent> = voice.speechTurns

    private var bubbleActive = false

    fun setBubbleActive(active: Boolean) {
        bubbleActive = active
    }

    /** One job per turn, so stopping one card never strands another turn's work (Stage 1 finding). */
    private val turnJobs = mutableMapOf<Long, Job>()
    private var switchJob: Job? = null

    /** Turns whose engine flow is still being collected (until its Done/Failed). */
    private val engineTurns = mutableSetOf<Long>()
    private val taintedTurns = mutableSetOf<Long>()
    private val statsTurns = mutableMapOf<Long, ReplyStats>()
    private val skillTurns = mutableMapOf<Long, String>()

    /** Typed chat turns of this chat; a retry or a re-run after a permission keeps the chat's skill. */
    private val typedTurns = mutableSetOf<Long>()
    private val markdown = ReplyMarkdown(chat, viewModelScope, compute, uptimeMs, parseMarkdown)
    private val cards = ToolCardQueue(this, chat, toolExecutor, clock, io, uptimeMs, viewModelScope, alwaysLabelFor)

    private val _inputResets = MutableStateFlow(0)

    /** Bumped whenever the VM clears the query; the UI owns the text field and clears it on change. */
    val inputResets: StateFlow<Int> = _inputResets

    val state: StateFlow<HomeUiState> =
        combine(
            settingsRepository.settings,
            local,
            phoneBrainMissing.onStart { emit(false) },
        ) { settings, l, missing ->
            derive(settings, l).copy(phoneBrainNudge = missing)
        }.flowOn(compute).stateIn(viewModelScope, SharingStarted.Eagerly, HomeUiState())

    private val persistence = ChatPersistence(chatStore, chat, viewModelScope, compute, parseMarkdown) {
        attachmentTurns.containsKey(it)
    }

    val chats: StateFlow<List<ChatEntity>> = persistence.chats

    suspend fun searchChats(q: String): List<ChatEntity> = persistence.search(q)

    private fun resolvePickedSkill(id: String?): Skill? =
        id?.let { skills.get(it)?.takeIf { s -> s.pickable } }

    private fun derive(settings: LauncherSettings, l: ChatThread.Local): HomeUiState {
        val hostedReady = settings.hostedUrl.isNotBlank() && settings.hostedModel.isNotBlank()
        val effectiveBrain = if (l.chatBrain == ChatStore.BRAIN_HOSTED && hostedReady) {
            ChatStore.BRAIN_HOSTED
        } else {
            ChatStore.BRAIN_PHONE
        }
        return HomeUiState(
            query = l.query,
            composerOpen = l.composerOpen,
            chatId = l.chatId,
            chatBrain = effectiveBrain,
            chatSkill = resolvePickedSkill(l.chatSkillId),
            thread = l.thread,
            card = (l.thread.lastOrNull() as? ThreadItem.AgentItem)?.card,
            toolCardPending = l.thread.any { ((it as? ThreadItem.AgentItem)?.card as? AgentCard.Stream)?.awaitingAnswer == true },
            actionableTurnId = l.actionableTurnId,
            settings = settings,
            settingsLoaded = true,
            attachment = l.attachment,
            attachmentIsNew = l.attachmentIsNew,
            attaching = l.attaching,
            attachError = l.attachError,
        )
    }

    /** Attaches what [uri] points at, in place of the current attachment. */
    fun attach(uri: String) {
        val store = attachments ?: return
        attachJob?.cancel()
        local.update { it.copy(attaching = true, attachError = null) }
        attachJob = viewModelScope.launch {
            val result = store.open(uri)
            if (result is AttachResult.Ok) {
                dropAttachment()
                local.update { it.copy(attachment = result.attachment, attachmentIsNew = true, attaching = false) }
            } else {
                local.update { it.copy(attaching = false, attachError = (result as AttachResult.Failed).message) }
            }
        }
    }

    fun removeAttachment() {
        attachJob?.cancel()
        dropAttachment()
    }

    /** Sends the new attachment with no words of the user's own. */
    fun summariseAttachment() { submitHome("", fromVoice = false) }

    /** Forgets the attachment and deletes its copy; a turn still reading it stops first. */
    private fun dropAttachment() {
        val old = local.value.attachment
        local.update { it.copy(attachment = null, attachmentIsNew = false, attaching = false, attachError = null) }
        if (old == null) return
        stopTurns(engineTurns.filter { attachmentTurns[it]?.attachment == old })
        attachments?.delete(old)
    }

    fun dismissTalkHint() {
        if (state.value.settings.talkHintShown) return
        viewModelScope.launch { settingsRepository.setTalkHintShown(true) }
    }

    fun onQueryChange(q: String) {
        local.update { it.copy(query = q) }
    }

    fun onSubmit() {
        submitHome(local.value.query, fromVoice = false)
    }

    /** Sends [text] as a typed message (the Flutter UI owns its text field) and returns the new turn's ID. */
    fun submitText(text: String): Long? = submitHome(text, fromVoice = false)

    /** The thread and actionable turn as they are right now, ahead of [state] (which is derived off the main thread). */
    internal fun liveThread(): Pair<List<ThreadItem>, Long?> = local.value.let { it.thread to it.actionableTurnId }

    /** The chat currently open, as it is right now. */
    internal fun liveChatId(): String? = local.value.chatId

    /** Submits a transcribed voice prompt directly on home and returns its turn ID (or null if blank). */
    override fun submitFromVoice(text: String): Long? = submitHome(text, fromVoice = true)

    /** Submits a transcribed voice prompt directly on home and returns its turn ID (or null if blank). */
    fun submitVoice(text: String): Long? = submitFromVoice(text)

    private fun submitHome(raw: String, fromVoice: Boolean): Long? {
        val attachment = local.value.attachment
        val isNew = attachment != null && local.value.attachmentIsNew
        val text = raw.trim().ifEmpty { if (isNew) CoreHolder.promptsAttachmentDefaultAsk() else return null }

        val history = historyFrom(local.value.thread)
        val turnId = nextTurnId++
        if (attachment != null) attachmentTurns[turnId] = FromAttachment(attachment, isNew)
        openChatJob?.cancel()
        openChatJob = null
        supersedeInFlight()
        voice.open(turnId)
        local.update {
            it.copy(
                query = "",
                composerOpen = false,
                chatId = it.chatId ?: UUID.randomUUID().toString(),
                attachmentIsNew = false,
                attachError = null,
                thread = it.thread +
                    ThreadItem.UserMsg(turnId, text, attachment?.name.takeIf { isNew }) +
                    ThreadItem.AgentItem(turnId, AgentCard.Working(THINKING_TEXT)),
                actionableTurnId = turnId,
                actionableShownAtMs = uptimeMs(),
            )
        }
        _inputResets.update { it + 1 }
        voice.announce(turnId, fromVoice)
        runTurn(
            turnId,
            text,
            history,
            source = when {
                bubbleActive && fromVoice -> TurnSource.BUBBLE
                fromVoice -> TurnSource.VOICE
                else -> TurnSource.BRAIN
            },
        )
        return turnId
    }

    override fun currentSettings(): LauncherSettings {
        val s = state.value.settings
        return if (bubbleActive) s.copy(voiceReply = true, voiceHandsFree = false) else s
    }

    override fun speechFlowFor(turnId: Long): Flow<String>? = voice.speechFlowFor(turnId)

    override fun visibleVoiceCard(): VisibleVoiceCard? = voice.visibleVoiceCard()

    override fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean = voice.confirmFromVoice(turnId, expectedCardId)

    override fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean = voice.cancelFromVoice(turnId, expectedCardId)

    override fun markMoreOnScreen(turnId: Long) = chat.markMoreOnScreen(turnId)

    fun onConfirm(turnId: Long) = cards.onConfirm(turnId)

    fun onPickContact(turnId: Long, option: ContactOption) = cards.onPickContact(turnId, option)

    fun onPermissionResult(turnId: Long, granted: Boolean) = cards.onPermissionResult(turnId, granted)

    /** Cancel on a pending card, or Stop on a running streamed turn. Only that turn is touched. */
    fun onCancelCard(turnId: Long) = cards.onCancelCard(turnId)

    fun setChatBrain(brain: String) {
        val normalized = if (brain == ChatStore.BRAIN_HOSTED) ChatStore.BRAIN_HOSTED else ChatStore.BRAIN_PHONE
        local.update { it.copy(chatBrain = normalized) }
        val id = local.value.chatId
        if (id != null && chatStore != null) {
            viewModelScope.launch { chatStore.setBrain(id, normalized) }
        }
    }

    fun setChatSkill(id: String?) {
        val normalized = id?.trim()?.ifEmpty { null }
        local.update { it.copy(chatSkillId = normalized) }
        val chatId = local.value.chatId
        if (chatId != null && chatStore != null) {
            viewModelScope.launch { chatStore.setSkill(chatId, normalized) }
        }
    }

    fun closeThread() {
        openChatJob?.cancel()
        openChatJob = null
        clearJobs()
        removeAttachment()
        attachmentTurns.clear()
        taintedTurns.clear()
        statsTurns.clear()
        skillTurns.clear()
        typedTurns.clear()
        local.update {
            it.copy(
                chatId = null,
                chatBrain = ChatStore.BRAIN_PHONE,
                chatSkillId = null,
                thread = emptyList(),
                actionableTurnId = null,
                composerOpen = false,
            )
        }
    }

    fun openChat(id: String) {
        if (chatStore == null) return
        if (local.value.chatId == id) return
        openChatJob?.cancel()
        val job = viewModelScope.launch {
            val items = persistence.load(id) { nextTurnId++ } ?: return@launch
            val savedChat = chatStore.chat(id) ?: persistence.chats.value.find { it.id == id }
            val loadedBrain = savedChat?.brain ?: ChatStore.BRAIN_PHONE
            val loadedSkillId = savedChat?.skill
            clearJobs()
            removeAttachment()
            attachmentTurns.clear()
            taintedTurns.clear()
            statsTurns.clear()
            skillTurns.clear()
            typedTurns.clear()
            local.update {
                it.copy(
                    chatId = id,
                    chatBrain = loadedBrain,
                    chatSkillId = loadedSkillId,
                    thread = items,
                    actionableTurnId = null,
                    composerOpen = false,
                )
            }
        }
        openChatJob = job
        job.invokeOnCompletion { if (openChatJob === job) openChatJob = null }
    }

    fun deleteChat() {
        val id = local.value.chatId
        closeThread()
        persistence.delete(id)
    }

    /** Re-runs a failed streamed turn with the same input, in the same card. */
    fun onRetry(turnId: Long) {
        val stream = chat.streamCard(turnId) ?: return
        if (stream.running || stream.failed?.retryable != true) return
        val thread = local.value.thread
        val idx = findAgentIndex(thread, turnId)
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd))
        supersedeInFlight()
        taintedTurns.remove(turnId)
        statsTurns.remove(turnId)
        chat.setAgentCard(turnId, AgentCard.Working(THINKING_TEXT), actionable = turnId)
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
            TurnAction.USE_DEFAULT_MODEL -> {
                if (switchJob?.isActive == true) return
                val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
                    try {
                        useDefaultModel()
                        chat.clearFailureAction(TurnAction.USE_DEFAULT_MODEL)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // The switch failed (e.g. storage): keep the card and its button so it can be tried again.
                    } finally {
                        if (switchJob === coroutineContext[Job]) switchJob = null
                    }
                }
                switchJob = job
                job.start()
            }
        }
    }

    /** Runs [input] through the engine and folds its events into this turn's card. */
    internal fun runTurn(
        turnId: Long,
        input: String,
        history: List<ChatTurn>,
        source: TurnSource? = null,
    ) {
        markdown.clearMarkdownState(turnId)
        engineTurns += turnId
        val hosted = state.value.chatBrain == ChatStore.BRAIN_HOSTED
        if (source == TurnSource.BRAIN) typedTurns += turnId
        val typed = source == TurnSource.BRAIN || (source == null && turnId in typedTurns)
        val pickedSkill = if (typed) resolvePickedSkill(local.value.chatSkillId)?.id else null
        if (pickedSkill != null) skillTurns[turnId] = pickedSkill else skillTurns.remove(turnId)
        launchTurnJob(turnId) {
            try {
                switchJob?.join()
                val from = attachmentTurns[turnId]
                val events = if (from == null) {
                    engine.run(turnId, input, history, hosted = hosted, source = source, pickedSkill = pickedSkill)
                } else {
                    engine.runAttachment(turnId, input, historyAbout(from.attachment, turnId), from.attachment, from.isNew)
                }
                events.collect { ev ->
                    onTurnEvent(turnId, input, ev)
                }
            } finally {
                // Not if a retry already replaced this turn's job.
                val current = turnJobs[turnId]
                if (current == null || current === coroutineContext[Job]) {
                    engineTurns -= turnId
                    taintedTurns -= turnId
                    statsTurns.remove(turnId)
                    skillTurns.remove(turnId)
                }
            }
        }
    }

    /** Replaces this turn's job. LAZY so the map holds it before the body runs (Main.immediate). */
    internal fun launchTurnJob(turnId: Long, block: suspend CoroutineScope.() -> Unit) {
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
        val card = chat.agentCard(turnId) ?: return
        // A stopped, failed or finished card ignores late events (a cancelled turn may still stream a bit).
        val live = card is AgentCard.Working || (card is AgentCard.Stream && card.running)
        if (!live) return
        when (ev) {
            is TurnEvent.Status -> when {
                ev.text == STOPPED_TEXT -> markStopped(turnId)
                card is AgentCard.Stream -> chat.updateStream(turnId) { it.copy(status = ev.text) }
                else -> chat.setAgentCard(turnId, AgentCard.Working(ev.text, canStop = true))
            }
            is TurnEvent.TextDelta -> {
                if (ev.text.isNotEmpty()) {
                    voice.send(turnId, ev.text)
                    markdown.append(turnId, ev.text)
                    markdown.scheduleMarkdownParse(turnId, input)
                } else if (card is AgentCard.Working) {
                    chat.updateStream(turnId, input) { it }
                }
            }
            is TurnEvent.ToolRequest -> {
                ev.reply.invokeOnCompletion { e ->
                    if (e != null) return@invokeOnCompletion
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    val result = ev.reply.getCompleted()
                    UndoRule.after(ev.call, result)?.let { undo ->
                        viewModelScope.launch { chat.updateStream(turnId, input) { it.copy(undo = undo) } }
                    }
                    if (!result.isError && com.prajanova.agent.host.apptools.notifications.Digest.isCatchUp(ev.call)) {
                        viewModelScope.launch {
                            val digest = withContext(io) { runCatching { digestFor(ev.call) }.getOrDefault(emptyList()) }
                            if (digest.isNotEmpty()) chat.updateStream(turnId, input) { it.copy(digest = digest) }
                        }
                    }
                }
                cards.onToolRequest(turnId, input, ev)
            }
            is TurnEvent.ReplyTainted -> {
                taintedTurns += turnId
            }
            is TurnEvent.Stats -> {
                statsTurns[turnId] = ev.stats
            }
            is TurnEvent.Done -> {
                cards.cancelTurnTools(turnId)
                val alreadyParsed = markdown.parsedText(turnId)
                val bufferedText = markdown.bufferedText(turnId)
                markdown.cancelMarkdownParse(turnId)
                val finalText = bufferedText ?: (card as? AgentCard.Stream)?.text.orEmpty()
                if (card is AgentCard.Working && finalText.isEmpty()) {
                    markdown.dropBuffer(turnId)
                    statsTurns.remove(turnId)
                    skillTurns.remove(turnId)
                    finishTurn(turnId, AgentCard.Status(NO_REPLY_TEXT))
                } else {
                    val stream = card as? AgentCard.Stream
                    val finalBlocks = markdown.resolveFinalBlocks(finalText, alreadyParsed, stream?.blocks)
                    val textFiles = withContext(io) { extractFileCardsFromText(finalText) }
                    markdown.dropBuffer(turnId)
                    val tainted = taintedTurns.remove(turnId)
                    val stats = statsTurns.remove(turnId)
                    val turnSkill = skillTurns.remove(turnId)
                    val fromFile = turnId in attachmentTurns
                    chat.updateStream(turnId, input) { s ->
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
                            tainted = s.tainted || tainted || fromFile,
                            fromFile = s.fromFile || fromFile,
                            stats = stats ?: s.stats,
                            skillId = s.skillId ?: turnSkill,
                        )
                    }
                    chat.clearActionable(turnId)
                    voice.close(turnId)
                }
            }
            is TurnEvent.Failed -> {
                cards.cancelTurnTools(turnId)
                val alreadyParsed = markdown.parsedText(turnId)
                val bufferedText = markdown.bufferedText(turnId)
                markdown.cancelMarkdownParse(turnId)
                val stream = card as? AgentCard.Stream
                val finalText = bufferedText ?: stream?.text.orEmpty()
                val finalBlocks = markdown.resolveFinalBlocks(finalText, alreadyParsed, stream?.blocks)
                markdown.dropBuffer(turnId)
                if (finalText.isEmpty()) voice.send(turnId, ev.message)
                voice.close(turnId)
                val tainted = taintedTurns.remove(turnId)
                statsTurns.remove(turnId)
                val turnSkill = skillTurns.remove(turnId)
                val fromFile = turnId in attachmentTurns
                chat.updateStream(turnId, input) {
                    if (!it.running) return@updateStream it
                    it.copy(
                        text = finalText,
                        blocks = finalBlocks,
                        running = false,
                        status = null,
                        toolCard = null,
                        queuedTools = 0,
                        failed = AgentCard.Stream.Failure(ev.message, ev.retryable, ev.action),
                        tainted = it.tainted || tainted || fromFile,
                        fromFile = it.fromFile || fromFile,
                        skillId = it.skillId ?: turnSkill,
                    )
                }
                chat.clearActionable(turnId)
            }
        }
    }

    /**
     * The Undo button under finished turn [turnId]: runs the inverse call through the normal tool path (a toggle's
     * undo still shows its confirm card), then adds what happened to the reply. False if there is nothing to undo.
     */
    fun undo(turnId: Long): Boolean {
        val stream = chat.streamCard(turnId) ?: return false
        val undo = stream.undo ?: return false
        if (stream.running) return false
        val input = stream.input
        chat.updateStream(turnId) { it.copy(undo = null, running = true, status = UNDOING_TEXT, failed = null) }
        val reply = kotlinx.coroutines.CompletableDeferred<com.prajanova.agent.core.ToolResult>()
        cards.onToolRequest(turnId, input, TurnEvent.ToolRequest(turnId, undo.call, reply))
        launchTurnJob(turnId) {
            val result = try {
                reply.await()
            } finally {
                cards.cancelTurnTools(turnId)
            }
            val line = when {
                result.text == USER_CANCELLED -> "Not undone."
                result.isError -> "Couldn't undo: ${result.text}"
                else -> "Undone: ${result.text}"
            }
            val text = (stream.text.trimEnd() + "\n\n" + line).trim()
            val blocks = withContext(compute) { com.prajanova.agent.voice.MdBlockList(parseMarkdown(text)) }
            chat.updateStream(turnId) { s ->
                if (!s.running) return@updateStream s
                s.copy(text = text, blocks = blocks, running = false, status = null, toolCard = null, queuedTools = 0)
            }
            chat.clearActionable(turnId)
        }
        return true
    }

    /** Marks a running card stopped: Working shows "Stopped"; a stream keeps its text with status "Stopped". */
    private fun markStopped(turnId: Long) {
        cards.cancelTurnTools(turnId)
        voice.close(turnId)
        val alreadyParsed = markdown.parsedText(turnId)
        val buffered = markdown.takeBufferedText(turnId)
        markdown.cancelMarkdownParse(turnId)
        statsTurns.remove(turnId)
        chat.markStopped(
            turnId,
            buffered,
            alreadyParsed,
            tainted = taintedTurns.remove(turnId),
            fromFile = turnId in attachmentTurns,
            skillId = skillTurns.remove(turnId),
        )
    }

    /** Stops these turns' cards now and their work: engine turns via cancel(), others by cancelling the job. */
    internal fun stopTurns(turnIds: List<Long>) {
        turnIds.forEach { markStopped(it) }
        turnIds.forEach { stopWork(it) }
    }

    internal fun stopWork(turnId: Long) {
        cards.cancelTurnTools(turnId)
        if (turnId !in engineTurns) {
            turnJobs.remove(turnId)?.cancel()
            return
        }
        cancelEngineTurns(listOf(turnId))
    }

    /**
     * Keeps collecting after cancel(): the engine ends the flow once generation stops, so late output
     * can't leak into the next turn (the card already ignores it).
     * If a flow still hasn't ended after [STOP_BACKSTOP_MS], its collector is dropped.
     */
    private fun cancelEngineTurns(turnIds: List<Long>) {
        val jobs = turnIds.associateWith { turnJobs[it] }
        viewModelScope.launch {
            for (turnId in turnIds) engine.cancel(turnId)
            delay(STOP_BACKSTOP_MS)
            for ((turnId, job) in jobs) {
                if (job != null && turnJobs[turnId] === job) turnJobs.remove(turnId)?.cancel()
            }
        }
    }

    /** A new message (or retry) stops every running turn; their cards show "Stopped". */
    internal fun supersedeInFlight() {
        val running = local.value.thread.mapNotNull { item ->
            val card = (item as? ThreadItem.AgentItem)?.card
            item.turnId.takeIf { card is AgentCard.Working || (card is AgentCard.Stream && card.running) }
        }
        stopTurns(running)
    }

    internal fun finishTurn(turnId: Long, card: AgentCard) {
        val tainted = taintedTurns.remove(turnId)
        val resolvedCard = if (tainted && card is AgentCard.Stream && !card.tainted) {
            card.copy(tainted = true)
        } else {
            card
        }
        markdown.clearMarkdownState(turnId)
        val spoken = when (resolvedCard) {
            is AgentCard.Answer -> resolvedCard.text
            is AgentCard.Done -> resolvedCard.text
            // A tap-only card says so, rather than inviting a spoken "yes" it would refuse.
            is AgentCard.Confirm -> (if (resolvedCard.voiceConfirmable) "Confirm: " else "Tap to confirm: ") +
                resolvedCard.lines.joinToString(", ")
            is AgentCard.Fallback -> resolvedCard.message
            else -> null
        }
        if (!spoken.isNullOrBlank()) voice.send(turnId, spoken)
        voice.close(turnId)
        chat.setAgentCard(
            turnId = turnId,
            card = resolvedCard,
            actionable = if (resolvedCard.isPending()) turnId else null,
            clearActionableIfTerminal = !resolvedCard.isPending(),
        )
        chat.scheduleDoneCollapse(turnId, resolvedCard)
    }

    /**
     * The thread is going away: running engine turns are cancelled and other work is dropped.
     */
    private fun clearJobs() {
        cards.cancelAll()
        val running = engineTurns.toList()
        if (running.isNotEmpty()) cancelEngineTurns(running)
        for (turnId in turnJobs.keys.toList()) {
            if (turnId !in engineTurns) turnJobs.remove(turnId)?.cancel()
        }
        chat.cancelDoneCollapses()
        markdown.clearAll()
        voice.closeAll()
    }

    override fun onCleared() {
        super.onCleared()
        cards.cancelAll()
        markdown.clearAll()
        voice.closeAll()
    }

    /** The chat before [turnId] that was about [attachment]: answers about another file must not leak into this one's. */
    private fun historyAbout(attachment: Attachment, turnId: Long): List<ChatTurn> =
        historyFrom(local.value.thread.filter { it.turnId < turnId && attachmentTurns[it.turnId]?.attachment == attachment })

    /** The home agent bar got focus: type in place on home. */
    fun openComposer() { local.update { it.copy(composerOpen = true) } }

    /** Back or a tap outside: drop focus and keyboard, keep the typed text. */
    fun closeComposer() { local.update { it.copy(composerOpen = false) } }

    /** Re-stamps visible tap guards on resume so cards cannot pre-arm while in the background. */
    fun onResumed() = chat.onResumed()

    companion object {
        internal const val DONE_DISMISS_MS = 3_000L
        internal const val THINKING_TEXT = "Thinking…"
        internal const val WORKING_TEXT = "Working…"
        internal const val STOPPED_TEXT = "Stopped"
        internal const val CANCELLED_TEXT = "Cancelled"
        internal const val USER_CANCELLED = "User cancelled"
        internal const val UNDOING_TEXT = "Undoing"
        internal const val TOOL_FAILED_TEXT = "Something went wrong"
        internal const val NO_REPLY_TEXT = "No reply"

        /** After cancel(), give the engine this long to end the flow before dropping the collector. */
        private const val STOP_BACKSTOP_MS = 5_000L

        /** At most 10 markdown re-parses per second while streaming. */
        internal const val MARKDOWN_THROTTLE_MS = 100L
    }
}
