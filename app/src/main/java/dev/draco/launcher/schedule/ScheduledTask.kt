package dev.draco.launcher.schedule

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.LocalTime
import kotlinx.coroutines.flow.Flow

/** Something Draco does by itself at [time] ("HH:mm") on [days] (one of [DAYS]): it answers [request] in a notification. */
@Entity(tableName = "tasks")
data class ScheduledTask(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val request: String,
    val time: String,
    val days: String,
) {
    /** The first run strictly after [now]. */
    fun nextRun(now: LocalDateTime): LocalDateTime {
        val at = LocalTime.parse(time)
        return (0L..7L).map { now.toLocalDate().plusDays(it).atTime(at) }.first { it.isAfter(now) && runsOn(it.dayOfWeek) }
    }

    private fun runsOn(day: DayOfWeek) = when (days) {
        "daily" -> true
        "weekdays" -> day < DayOfWeek.SATURDAY
        "weekends" -> day >= DayOfWeek.SATURDAY
        else -> day.name.equals(days, ignoreCase = true)
    }

    /** "Every day at 07:00". */
    val whenText: String
        get() = when (days) {
            "daily" -> "Every day"
            "weekdays" -> "Weekdays"
            "weekends" -> "Weekends"
            else -> "Every " + days.replaceFirstChar { it.uppercase() }
        } + " at $time"

    companion object {
        val DAYS = listOf("daily", "weekdays", "weekends") + DayOfWeek.entries.map { it.name.lowercase() }
    }
}

@Dao
interface ScheduledTaskDao {
    @Insert suspend fun insert(task: ScheduledTask): Long

    @Query("SELECT * FROM tasks ORDER BY time, id")
    fun observe(): Flow<List<ScheduledTask>>

    @Query("SELECT * FROM tasks WHERE id = :id")
    suspend fun get(id: Long): ScheduledTask?

    @Query("DELETE FROM tasks WHERE id = :id")
    suspend fun delete(id: Long)
}

@Database(entities = [ScheduledTask::class], version = 1, exportSchema = false)
abstract class ScheduledTaskDb : RoomDatabase() {
    abstract fun dao(): ScheduledTaskDao
}
