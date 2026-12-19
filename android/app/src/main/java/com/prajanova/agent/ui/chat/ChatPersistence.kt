package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.ChatEntity
import com.prajanova.agent.core.ChatMessage
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.TurnEngine
import com.prajanova.agent.voice.MdBlock
import com.prajanova.agent.voice.MdBlockList
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saves the thread to [store] whenever its finished messages change, and opens, searches and deletes saved chats. */
internal class ChatPersistence(
    private val store: ChatStore?,
    private val engine: TurnEngine,
    private val chat: ChatThread,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val parseMarkdown: (String) -> List<MdBlock>,
    /** True for a turn that answered from the attached file. */
    private val fromAttachment: (Long) -> Boolean,
) {
    private val reopenedFileTurns = mutableSetOf<Long>()

    val chats: StateFlow<List<ChatEntity>> = (store?.chats ?: flowOf(emptyList()))
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    init {
        if (store != null) {
            scope.launch {
                chat.local
                    .map { Triple(it.chatId, saveableMessages(it.thread), it.chatBrain) }
                    .distinctUntilChanged()
                    .buffer(Channel.UNLIMITED)
                    .collect { (id, messages, brain) ->
                        if (id != null && messages.isNotEmpty()) {
                            store.save(id, messages, brain)
                        }
                    }
            }
        }
    }

    suspend fun search(q: String): List<ChatEntity> = store?.search(q) ?: emptyList()

    /**
     * Chat [id] as thread items with fresh turn IDs from [newTurnId], and the turns that answered from a file;
     * null if it has no messages.
     */
    suspend fun load(id: String, newTurnId: () -> Long): Pair<List<ThreadItem>, Set<Long>>? {
        val store = store ?: return null
        val saved = store.messages(id)
        if (saved.isEmpty()) return null
        val parsedBlocks = withContext(compute) {
            saved.map { m -> if (m.fromUser) null else MdBlockList(parseMarkdown(m.text)) }
        }
        var currentTurnId: Long? = null
        var lastUserText = ""
        val items = ArrayList<ThreadItem>(saved.size)
        val fileTurns = HashSet<Long>()
        for (i in saved.indices) {
            val m = saved[i]
            if (m.fromUser) {
                val tid = newTurnId()
                currentTurnId = tid
                lastUserText = m.text
                items += ThreadItem.UserMsg(tid, m.text, m.attachment)
            } else {
                val tid = currentTurnId ?: newTurnId().also { currentTurnId = it }
                if (m.fromFile) fileTurns += tid
                engine.rememberReopened(m.text, m.fromFile)
                items += ThreadItem.AgentItem(
                    tid,
                    AgentCard.Stream(
                        input = lastUserText,
                        text = m.text,
                        blocks = parsedBlocks[i] ?: MdBlockList(),
                        running = false,
                    ),
                )
            }
        }
        return items to fileTurns
    }

    /** The open chat's answers that came from a file, so they are saved as such again. */
    fun setReopenedFileTurns(turns: Set<Long>) {
        reopenedFileTurns.clear()
        reopenedFileTurns.addAll(turns)
    }

    fun delete(id: String?) {
        if (id != null && store != null) {
            scope.launch { store.delete(id) }
        }
    }

    private fun saveableMessages(thread: List<ThreadItem>): List<ChatMessage> = thread.mapNotNull { item ->
        when (item) {
            is ThreadItem.UserMsg -> ChatMessage(
                fromUser = true,
                text = item.text,
                attachment = item.attachment,
                fromFile = false,
            )
            is ThreadItem.AgentItem -> {
                val text = when (val c = item.card) {
                    is AgentCard.Answer -> c.text
                    is AgentCard.Done -> c.text
                    is AgentCard.Stream -> c.text.takeIf { !c.running && it.isNotBlank() }
                    else -> null
                }
                text?.let {
                    ChatMessage(
                        fromUser = false,
                        text = it,
                        attachment = null,
                        fromFile = item.turnId in reopenedFileTurns || fromAttachment(item.turnId),
                    )
                }
            }
        }
    }
}
