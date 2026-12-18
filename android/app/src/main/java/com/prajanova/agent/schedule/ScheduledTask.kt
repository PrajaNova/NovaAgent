package com.prajanova.agent.schedule

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Update
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.flow.Flow

/** Something NovaAgent does by itself at [time] ("HH:mm") on [days] (one of [DAYS], or comma-joined day names): it answers [request] in a notification. */
@Entity(tableName = "tasks")
data class ScheduledTask(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val request: String,
    val time: String,
    val days: String,
    @ColumnInfo(defaultValue = "1") val enabled: Boolean = true,
) {
    /** The first run strictly after [now]. */
    fun nextRun(now: LocalDateTime): LocalDateTime {
        val at = LocalTime.parse(time)
        return (0L..7L).map { now.toLocalDate().plusDays(it).atTime(at) }.first { it.isAfter(now) && runsOn(it.dayOfWeek) }
    }

    /** The days of the week on which this task runs. */
    fun selectedDays(): Set<DayOfWeek> = parseDays(days)

    private fun runsOn(day: DayOfWeek) = day in selectedDays()

    /** "Every day at 07:00", or "Monday, Wednesday at 07:00". */
    val whenText: String
        get() {
            val prefix = when (days.trim().lowercase()) {
                "daily" -> "Every day"
                "weekdays" -> "Weekdays"
                "weekends" -> "Weekends"
                else -> {
                    val list = DayOfWeek.entries.filter { it in selectedDays() }
                    when (list.size) {
                        0 -> days
                        1 -> "Every " + list.single().displayName()
                        DayOfWeek.entries.size -> "Every day"
                        else -> list.joinToString(", ") { it.displayName() }
                    }
                }
            }
            val base = "$prefix at $time"
            return if (enabled) base else "$base · Off"
        }

    companion object {
        val DAYS = listOf("daily", "weekdays", "weekends") + DayOfWeek.entries.map { it.name.lowercase() }
        private val WEEKDAYS = setOf(
            DayOfWeek.MONDAY,
            DayOfWeek.TUESDAY,
            DayOfWeek.WEDNESDAY,
            DayOfWeek.THURSDAY,
            DayOfWeek.FRIDAY,
        )
        private val WEEKENDS = setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY)

        fun parseDays(days: String): Set<DayOfWeek> = when (days.trim().lowercase()) {
            "daily" -> DayOfWeek.entries.toSet()
            "weekdays" -> WEEKDAYS
            "weekends" -> WEEKENDS
            else -> days.split(',')
                .mapNotNull { part ->
                    val name = part.trim()
                    DayOfWeek.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
                }
                .toSet()
        }

        fun formatDays(selected: Set<DayOfWeek>): String {
            val ordered = DayOfWeek.entries.filter { it in selected }
            val set = ordered.toSet()
            return when (set) {
                DayOfWeek.entries.toSet() -> "daily"
                WEEKDAYS -> "weekdays"
                WEEKENDS -> "weekends"
                else -> ordered.joinToString(",") { it.name.lowercase() }
            }
        }

        private fun DayOfWeek.displayName(): String =
            name.lowercase().replaceFirstChar { it.uppercase() }
    }
}

@Dao
interface ScheduledTaskDao {
    @Insert suspend fun insert(task: ScheduledTask): Long

    @Update suspend fun update(task: ScheduledTask)

    @Query("SELECT * FROM tasks ORDER BY time, id")
    fun observe(): Flow<List<ScheduledTask>>

    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun get(id: Long): ScheduledTask?

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE tasks SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)
}

@Database(entities = [ScheduledTask::class], version = 2, exportSchema = false)
abstract class ScheduledTaskDb : RoomDatabase() {
    abstract fun dao(): ScheduledTaskDao

    companion object {
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE tasks ADD COLUMN enabled INTEGER NOT NULL DEFAULT 1")
            }
        }
    }
}
