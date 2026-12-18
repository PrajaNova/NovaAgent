package com.prajanova.agent.chats

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** One persisted message in a saved chat. */
data class ChatMessage(
    val fromUser: Boolean,
    val text: String,
    val attachment: String? = null,
    val fromFile: Boolean = false,
)

/**
 * Persists chats and their messages in Room. Best effort: read/write failures are logged and
 * never crash the chat.
 */
class ChatStore(
    private val dao: ChatDao,
    private val clock: () -> Long,
    private val log: (String) -> Unit = {},
) {
    private val deletedIds = HashSet<String>()
    private val writeLock = Mutex()

    val chats: Flow<List<ChatEntity>> = dao.observeChats().catch { e ->
        if (e is CancellationException) throw e
        log("observe chats failed: $e")
        emit(emptyList())
    }

    suspend fun messages(id: String): List<MessageEntity> = try {
        dao.messages(id)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("read messages failed: $e")
        emptyList()
    }

    suspend fun search(q: String): List<ChatEntity> = try {
        dao.search(q)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("search chats failed: $e")
        emptyList()
    }

    suspend fun save(id: String, messages: List<ChatMessage>) {
        if (messages.isEmpty()) return
        writeLock.withLock {
            if (id in deletedIds) return
            try {
                val existing = dao.messages(id)
                if (existing.size == messages.size && existing.indices.all { i ->
                        val m = existing[i]
                        val next = messages[i]
                        m.fromUser == next.fromUser &&
                            m.text == next.text &&
                            m.attachment == next.attachment &&
                            m.fromFile == next.fromFile
                    }
                ) {
                    return
                }
                val title = titleFrom(messages)
                val entities = messages.mapIndexed { index, m ->
                    MessageEntity(
                        chatId = id,
                        position = index,
                        fromUser = m.fromUser,
                        text = m.text,
                        attachment = m.attachment,
                        fromFile = m.fromFile,
                    )
                }
                dao.saveChat(ChatEntity(id = id, title = title, updatedAt = clock()), entities)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("save chat failed: $e")
            }
        }
    }

    suspend fun delete(id: String) {
        writeLock.withLock {
            deletedIds.add(id)
            try {
                dao.deleteChat(id)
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
        private const val MAX_TITLE_CHARS = 80
        private val WHITESPACE = Regex("\\s+")
    }
}
