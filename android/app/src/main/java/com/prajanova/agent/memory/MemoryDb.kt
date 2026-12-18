package com.prajanova.agent.memory

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** One thing the user said about themselves. [key] names the topic ("car_location"), so a newer fact replaces the old one. */
@Entity(tableName = "memories")
data class Memory(@PrimaryKey val key: String, val text: String, val updatedAt: Long)

@Dao
interface MemoryDao {
    @Upsert suspend fun save(memory: Memory)

    @Query("SELECT * FROM memories ORDER BY updatedAt DESC, `key`")
    fun observe(): Flow<List<Memory>>

    @Query("DELETE FROM memories WHERE `key` = :key")
    suspend fun delete(key: String): Int
}

@Database(entities = [Memory::class], version = 1, exportSchema = false)
abstract class MemoryDb : RoomDatabase() {
    abstract fun dao(): MemoryDao
}
