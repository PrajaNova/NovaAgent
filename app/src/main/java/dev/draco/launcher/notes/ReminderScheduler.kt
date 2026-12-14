package dev.draco.launcher.notes

import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit

/** Schedules inexact reminders via WorkManager. */
class ReminderScheduler(private val workManager: WorkManager) {
    /** Returns false when [at] is not after [now]. */
    fun schedule(text: String, at: LocalDateTime, now: LocalDateTime): Boolean {
        val delay = Duration.between(now, at).toMillis()
        if (delay <= 0) return false
        val request = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(ReminderWorker.KEY_TEXT, text).build())
            .addTag(TAG)
            .build()
        workManager.enqueue(request)
        return true
    }

    companion object {
        const val TAG = "reminder"
    }
}
