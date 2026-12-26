package com.prajanova.agent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.ChatRecord
import uniffi.nova_ffi.ChatsStore
import uniffi.nova_ffi.MessageRecord
import uniffi.nova_ffi.ReplyStats

data class ChatEntity(
    val id: String,
    val title: String,
    val updatedAt: Long,
    val brain: String = ChatStore.BRAIN_PHONE,
    /** Search results only: the newest message that matches, or null when only the title matched. */
    val snippet: String? = null,
    val skill: String? = null,
)

data class MessageEntity(
    val chatId: String,
    val position: Int,
    val fromUser: Boolean,
    val text: String,
    val attachment: String? = null,
    val fromFile: Boolean = false,
    val tainted: Boolean = false,
    val thinking: String? = null,
    val stats: ReplyStats? = null,
    val skillId: String? = null,
)

/** One persisted message in a saved chat. */
data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val attachment: String? = null,
    val fromFile: Boolean = false,
    val tainted: Boolean = false,
    val thinking: String? = null,
    val stats: ReplyStats? = null,
    val skillId: String? = null,
)

/**
 * Persists chats and their messages in SQLite via `nova-store`. Best effort: read/write failures
 * are logged and never crash the chat.
 */
class ChatStore(
    private val store: ChatsStore,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val deletedIds = HashSet<String>()
    private val writeLock = Mutex()
    private val changes = MutableStateFlow(0L)

    val chats: Flow<List<ChatEntity>> = changes
        .map {
            withContext(Dispatchers.IO) { store.allChats().map { it.toEntity() } }
        }
        .catch { e ->
            if (e is CancellationException) throw e
            log("observe chats failed: $e")
            emit(emptyList())
        }

    suspend fun chat(id: String): ChatEntity? = try {
        withContext(Dispatchers.IO) {
            store.allChats().find { it.id == id }?.toEntity()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("read chat failed: $e")
        null
    }

    suspend fun messages(id: String): List<MessageEntity> = try {
        withContext(Dispatchers.IO) {
            store.messages(id).map { it.toEntity() }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("read messages failed: $e")
        emptyList()
    }

    suspend fun search(q: String): List<ChatEntity> = try {
        withContext(Dispatchers.IO) {
            store.searchHits(q).map { it.chat.toEntity().copy(snippet = it.snippet) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("search chats failed: $e")
        emptyList()
    }

    suspend fun save(
        id: String,
        messages: List<ChatMessage>,
        brain: String = BRAIN_PHONE,
        skill: String? = null,
    ) {
        if (messages.isEmpty()) return
        writeLock.withLock {
            if (id in deletedIds) return
            try {
                val existing = withContext(Dispatchers.IO) { store.messages(id) }
                if (existing.size == messages.size && existing.indices.all { i ->
                        val m = existing[i]
                        val next = messages[i]
                        m.fromUser == next.fromUser &&
                            m.text == next.text &&
                            m.attachment == next.attachment &&
                            m.fromFile == next.fromFile &&
                            m.tainted == next.tainted &&
                            m.thinking == next.thinking &&
                            m.stats == next.stats &&
                            m.skillId == next.skillId
                    }
                ) {
                    return
                }
                val title = titleFrom(messages)
                val records = messages.mapIndexed { index, m ->
                    MessageRecord(
                        chatId = id,
                        position = index,
                        fromUser = m.fromUser,
                        text = m.text,
                        attachment = m.attachment,
                        fromFile = m.fromFile,
                        tainted = m.tainted,
                        thinking = m.thinking,
                        stats = m.stats,
                        skillId = m.skillId,
                    )
                }
                withContext(Dispatchers.IO) {
                    store.saveChat(
                        ChatRecord(id = id, title = title, updatedAt = clock(), brain = brain, skill = skill),
                        records,
                    )
                }
                changes.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("save chat failed: $e")
            }
        }
    }

    /** Gives chat [id] the user's own [title]; later saves keep it. False if there is no such chat or it failed. */
    suspend fun rename(id: String, title: String): Boolean = writeLock.withLock {
        try {
            val ok = withContext(Dispatchers.IO) { store.renameChat(id, title) }
            changes.update { it + 1 }
            ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("rename chat failed: $e")
            false
        }
    }

    suspend fun setBrain(id: String, brain: String) {
        writeLock.withLock {
            try {
                withContext(Dispatchers.IO) { store.setChatBrain(id, brain) }
                changes.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("set chat brain failed: $e")
            }
        }
    }

    suspend fun setSkill(id: String, skill: String?) {
        writeLock.withLock {
            try {
                withContext(Dispatchers.IO) { store.setChatSkill(id, skill) }
                changes.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("set chat skill failed: $e")
            }
        }
    }

    suspend fun resetHostedChats() {
        writeLock.withLock {
            try {
                withContext(Dispatchers.IO) { store.resetHostedChats() }
                changes.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("reset hosted chats failed: $e")
            }
        }
    }

    suspend fun delete(id: String) {
        writeLock.withLock {
            deletedIds.add(id)
            try {
                withContext(Dispatchers.IO) { store.deleteChat(id) }
                changes.update { it + 1 }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("delete chat failed: $e")
            }
        }
    }

    private fun titleFrom(messages: List<ChatMessage>): String {
        val raw = (messages.firstOrNull { it.fromUser } ?: messages.first()).text
        return raw.replace(WHITESPACE, " ").trim().take(MAX_TITLE_CHARS).ifEmpty { "Chat" }
    }

    companion object {
        const val BRAIN_PHONE = "phone"
        const val BRAIN_HOSTED = "hosted"
        private const val MAX_TITLE_CHARS = 80
        private val WHITESPACE = Regex("\\s+")
    }
}

private fun ChatRecord.toEntity(): ChatEntity =
    ChatEntity(id = id, title = title, updatedAt = updatedAt, brain = brain, skill = skill)

private fun MessageRecord.toEntity(): MessageEntity =
    MessageEntity(
        chatId = chatId,
        position = position,
        fromUser = fromUser,
        text = text,
        attachment = attachment,
        fromFile = fromFile,
        tainted = tainted,
        thinking = thinking,
        stats = stats,
        skillId = skillId,
    )
