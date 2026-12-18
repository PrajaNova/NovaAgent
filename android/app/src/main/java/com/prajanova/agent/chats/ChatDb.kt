package com.prajanova.agent.chats

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "chats")
data class ChatEntity(
    @PrimaryKey val id: String,
    val title: String,
    val updatedAt: Long,
)

@Entity(
    tableName = "messages",
    primaryKeys = ["chatId", "position"],
    foreignKeys = [
        ForeignKey(
            entity = ChatEntity::class,
            parentColumns = ["id"],
            childColumns = ["chatId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class MessageEntity(
    val chatId: String,
    val position: Int,
    val fromUser: Boolean,
    val text: String,
    val attachment: String? = null,
    val fromFile: Boolean = false,
)

@Dao
interface ChatDao {
    @Query("SELECT * FROM chats ORDER BY updatedAt DESC, id")
    fun observeChats(): Flow<List<ChatEntity>>

    @Query("SELECT * FROM messages WHERE chatId = :chatId ORDER BY position ASC")
    suspend fun messages(chatId: String): List<MessageEntity>

    @Upsert
    suspend fun upsertChat(chat: ChatEntity)

    @Query("DELETE FROM messages WHERE chatId = :chatId")
    suspend fun deleteMessages(chatId: String)

    @Insert
    suspend fun insertMessages(messages: List<MessageEntity>)

    @Transaction
    suspend fun saveChat(chat: ChatEntity, messages: List<MessageEntity>) {
        upsertChat(chat)
        deleteMessages(chat.id)
        insertMessages(messages)
    }

    @Query("DELETE FROM chats WHERE id = :id")
    suspend fun deleteChat(id: String)

    @Query(
        "SELECT * FROM chats WHERE instr(lower(title), lower(:q)) > 0 " +
            "OR EXISTS (SELECT 1 FROM messages WHERE messages.chatId = chats.id AND instr(lower(messages.text), lower(:q)) > 0) " +
            "ORDER BY updatedAt DESC, id",
    )
    suspend fun search(q: String): List<ChatEntity>
}

@Database(entities = [ChatEntity::class, MessageEntity::class], version = 1, exportSchema = false)
abstract class ChatDb : RoomDatabase() {
    abstract fun dao(): ChatDao
}
