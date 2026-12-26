package com.prajanova.agent.chat

import com.prajanova.agent.core.ChatEntity
import com.prajanova.agent.core.ChatMessage
import com.prajanova.agent.core.ChatStore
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
    private val chat: ChatThread,
    private val scope: CoroutineScope,
    private val compute: CoroutineDispatcher,
    private val parseMarkdown: (String) -> List<MdBlock>,
    /** True for a turn that answered from the attached file. */
    private val fromAttachment: (Long) -> Boolean,
) {
    val chats: StateFlow<List<ChatEntity>> = (store?.chats ?: flowOf(emptyList()))
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private data class SaveKey(
        val id: String?,
        val messages: List<ChatMessage>,
        val brain: String,
        val skill: String?,
    )

    init {
        if (store != null) {
            scope.launch {
                chat.local
                    .map { SaveKey(it.chatId, saveableMessages(it.thread), it.chatBrain, it.chatSkillId) }
                    .distinctUntilChanged()
                    .buffer(Channel.UNLIMITED)
                    .collect { (id, messages, brain, skill) ->
                        if (id != null && messages.isNotEmpty()) {
                            store.save(id, messages, brain, skill)
                        }
                    }
            }
        }
    }

    suspend fun search(q: String): List<ChatEntity> = store?.search(q) ?: emptyList()

    /** Chat [id] as thread items with fresh turn IDs from [newTurnId], or null if it has no messages. */
    suspend fun load(id: String, newTurnId: () -> Long): List<ThreadItem>? {
        val store = store ?: return null
        val saved = store.messages(id)
        if (saved.isEmpty()) return null
        val parsedBlocks = withContext(compute) {
            saved.map { m -> if (m.fromUser) null else MdBlockList(parseMarkdown(m.text)) }
        }
        var currentTurnId: Long? = null
        var lastUserText = ""
        val items = ArrayList<ThreadItem>(saved.size)
        for (i in saved.indices) {
            val m = saved[i]
            if (m.fromUser) {
                val tid = newTurnId()
                currentTurnId = tid
                lastUserText = m.text
                items += ThreadItem.UserMsg(tid, m.text, m.attachment, m.thinking)
            } else {
                val tid = currentTurnId ?: newTurnId().also { currentTurnId = it }
                items += ThreadItem.AgentItem(
                    tid,
                    AgentCard.Stream(
                        input = lastUserText,
                        text = m.text,
                        blocks = parsedBlocks[i] ?: MdBlockList(),
                        running = false,
                        tainted = m.tainted,
                        fromFile = m.fromFile,
                        stats = m.stats,
                        skillId = m.skillId,
                    ),
                )
            }
        }
        return items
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
                tainted = false,
                thinking = item.thinking,
            )
            is ThreadItem.AgentItem -> {
                val c = item.card
                val text = when (c) {
                    is AgentCard.Answer -> c.text
                    is AgentCard.Done -> c.text
                    is AgentCard.Stream -> c.text.takeIf { !c.running && it.isNotBlank() }
                    else -> null
                }
                val fromFile = (c as? AgentCard.Stream)?.fromFile == true || fromAttachment(item.turnId)
                val tainted = (c as? AgentCard.Stream)?.tainted == true || fromFile
                val stats = (c as? AgentCard.Stream)?.stats
                val skillId = (c as? AgentCard.Stream)?.skillId
                text?.let {
                    ChatMessage(
                        fromUser = false,
                        text = it,
                        attachment = null,
                        fromFile = fromFile,
                        tainted = tainted,
                        stats = stats,
                        skillId = skillId,
                    )
                }
            }
        }
    }
}
