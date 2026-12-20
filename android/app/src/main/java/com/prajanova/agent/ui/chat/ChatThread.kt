package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.ChatTurn
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.platform.attach.Attachment
import com.prajanova.agent.voice.MdBlockList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * The chat thread's state and its card changes: which card each turn shows, which turn takes taps, and when a
 * card's tap guard starts. The other chat pieces read and change the thread only through this.
 */
internal class ChatThread(
    private val scope: CoroutineScope,
    private val uptimeMs: () -> Long,
    /** Called after a turn's card is replaced, with the card as shown. */
    private val onCardSet: (turnId: Long, shown: AgentCard) -> Unit,
) {
    data class Local(
        val query: String = "",
        val composerOpen: Boolean = false,
        val chatId: String? = null,
        val chatBrain: String = com.prajanova.agent.core.ChatStore.BRAIN_PHONE,
        val thread: List<ThreadItem> = emptyList(),
        val actionableTurnId: Long? = null,
        val actionableShownAtMs: Long = 0L,
        val attachment: Attachment? = null,
        val attachmentIsNew: Boolean = false,
        val attaching: Boolean = false,
        val attachError: String? = null,
    )

    val local = MutableStateFlow(Local())
    private val dismissJobs = mutableMapOf<Long, Job>()

    fun agentCard(turnId: Long): AgentCard? {
        val thread = local.value.thread
        return (thread.getOrNull(findAgentIndex(thread, turnId)) as? ThreadItem.AgentItem)?.card
    }

    fun streamCard(turnId: Long): AgentCard.Stream? = agentCard(turnId) as? AgentCard.Stream

    private sealed interface VisiblePrompt {
        class Tool(val card: AgentCard) : VisiblePrompt {
            override fun equals(other: Any?): Boolean = other is Tool && card === other.card
            override fun hashCode(): Int = System.identityHashCode(card)
        }
    }

    private fun visiblePromptOf(stream: AgentCard.Stream): VisiblePrompt? = when {
        !stream.running -> null
        stream.toolCard != null -> VisiblePrompt.Tool(stream.toolCard)
        else -> null
    }

    private fun stampVisible(prev: AgentCard.Stream, next: AgentCard.Stream): AgentCard.Stream {
        val prevVisible = visiblePromptOf(prev)
        val nextVisible = visiblePromptOf(next)
        if (prevVisible == nextVisible) return next
        val now = uptimeMs()
        return when (nextVisible) {
            is VisiblePrompt.Tool -> next.copy(toolCardShownAtMs = now)
            null -> next
        }
    }

    /** Applies [change] to the turn's stream card; a Working card becomes a stream first when [input] is given. */
    fun updateStream(turnId: Long, input: String? = null, change: (AgentCard.Stream) -> AgentCard.Stream) {
        val current = when (val c = agentCard(turnId)) {
            is AgentCard.Stream -> c
            is AgentCard.Working -> AgentCard.Stream(input ?: return)
            else -> return
        }
        setAgentCard(turnId, stampVisible(current, change(current)))
    }

    fun setActionable(turnId: Long) {
        local.update { it.copy(actionableTurnId = turnId) }
    }

    fun clearActionable(turnId: Long) {
        local.update { if (it.actionableTurnId == turnId) it.copy(actionableTurnId = null) else it }
    }

    fun isStreamOrWorking(turnId: Long): Boolean {
        val c = agentCard(turnId) ?: return false
        return c is AgentCard.Working || (c is AgentCard.Stream && c.running)
    }

    fun setAgentCard(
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
        onCardSet(turnId, shown)
    }

    /**
     * Moves the finished card of [turnId] to [newId] and adds [next] for [turnId] at the end, so each task of a
     * task list gets its own message while the engine, Stop and tool cards keep using [turnId].
     */
    fun splitAgentCard(turnId: Long, newId: Long, next: AgentCard) {
        local.update { l ->
            val idx = findAgentIndex(l.thread, turnId)
            if (idx < 0) return@update l
            val old = l.thread[idx] as ThreadItem.AgentItem
            val nextThread = l.thread.toMutableList().apply {
                this[idx] = old.copy(turnId = newId)
                add(ThreadItem.AgentItem(turnId, next))
            }
            l.copy(thread = nextThread)
        }
    }

    fun scheduleDoneCollapse(turnId: Long, card: AgentCard) {
        if (card !is AgentCard.Done || card.collapsed) return
        dismissJobs.remove(turnId)?.cancel()
        dismissJobs[turnId] = scope.launch {
            delay(ChatViewModel.DONE_DISMISS_MS)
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

    fun clearFailureAction(action: TurnAction) {
        local.update { l ->
            var changed = false
            val nextThread = l.thread.map { item ->
                val stream = (item as? ThreadItem.AgentItem)?.card as? AgentCard.Stream
                val failed = stream?.failed
                if (failed?.action == action) {
                    changed = true
                    item.copy(card = stream.copy(failed = failed.copy(action = null)))
                } else {
                    item
                }
            }
            if (changed) l.copy(thread = nextThread) else l
        }
    }

    /** Standalone Confirm / ChooseContact / NeedsPermission cards start their tap guard when shown. */
    private fun stampShown(card: AgentCard, now: Long): AgentCard = when (card) {
        is AgentCard.Confirm -> card.copy(shownAtMs = now)
        is AgentCard.ChooseContact -> card.copy(shownAtMs = now)
        is AgentCard.NeedsPermission -> card.copy(shownAtMs = now)
        else -> card
    }

    private fun restampGuards(stream: AgentCard.Stream, now: Long): AgentCard.Stream =
        if (stream.toolCard != null) stream.copy(toolCardShownAtMs = now) else stream

    /** Marks a running card stopped: Working shows "Stopped"; a stream keeps its text with status "Stopped". */
    fun markStopped(
        turnId: Long,
        buffered: String?,
        alreadyParsed: String?,
        tainted: Boolean = false,
        fromFile: Boolean = false,
    ) {
        when (val c = agentCard(turnId)) {
            is AgentCard.Working -> {
                if (buffered.isNullOrEmpty()) {
                    setAgentCard(turnId, AgentCard.Status(ChatViewModel.STOPPED_TEXT))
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
                            status = ChatViewModel.STOPPED_TEXT,
                            tainted = tainted || fromFile,
                            fromFile = fromFile,
                        ),
                    )
                }
            }
            is AgentCard.Stream -> if (c.running) {
                val finalText = buffered ?: c.text
                // Never leave stale prefix blocks hiding unparsed trailing text when stopped mid-throttle.
                val finalBlocks = if (alreadyParsed == finalText) c.blocks else MdBlockList()
                setAgentCard(
                    turnId,
                    c.copy(
                        text = finalText,
                        blocks = finalBlocks,
                        running = false,
                        status = ChatViewModel.STOPPED_TEXT,
                        toolCard = null,
                        queuedTools = 0,
                        tainted = c.tainted || tainted || fromFile,
                        fromFile = c.fromFile || fromFile,
                    ),
                )
            }
            else -> return
        }
        clearActionable(turnId)
    }

    fun cancelDoneCollapses() {
        dismissJobs.values.forEach { it.cancel() }
        dismissJobs.clear()
    }

    fun markMoreOnScreen(turnId: Long) {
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
}

internal fun findAgentIndex(thread: List<ThreadItem>, turnId: Long): Int =
    thread.indexOfFirst { it is ThreadItem.AgentItem && it.turnId == turnId }

internal fun AgentCard.isPending(): Boolean =
    this is AgentCard.Confirm || this is AgentCard.ChooseContact || this is AgentCard.NeedsPermission

internal fun historyFrom(items: List<ThreadItem>): List<ChatTurn> = items.mapNotNull { item ->
    when (item) {
        is ThreadItem.UserMsg -> ChatTurn(fromUser = true, text = item.text)
        is ThreadItem.AgentItem -> when (val c = item.card) {
            is AgentCard.Answer -> ChatTurn(fromUser = false, text = c.text)
            is AgentCard.Done -> ChatTurn(fromUser = false, text = c.text)
            is AgentCard.Stream -> c.text.takeIf { !c.running && it.isNotBlank() }?.let {
                ChatTurn(fromUser = false, text = it, tainted = c.tainted || c.fromFile, fromFile = c.fromFile)
            }
            else -> null
        }
    }
}
