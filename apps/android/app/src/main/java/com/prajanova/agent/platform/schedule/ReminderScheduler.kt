package com.prajanova.agent.platform.schedule

import com.prajanova.agent.platform.widget.TodayWidget
import uniffi.nova_ffi.WidgetsStore
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import java.time.Duration
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Schedules exact alarms for on-time reminders with a WorkManager backup across reboots. */
class ReminderScheduler(
    private val context: Context,
    private val workManager: WorkManager,
    /** Saves each reminder for the Today widget; null in tests. */
    private val widgets: WidgetsStore? = null,
) {
    private val alarms = context.getSystemService(AlarmManager::class.java)

    /** Returns false when [at] is not after [now]. */
    fun schedule(text: String, at: LocalDateTime, now: LocalDateTime): Boolean {
        val delay = Duration.between(now, at).toMillis()
        if (delay <= 0) return false
        val triggerAt = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val key = keyFor(triggerAt, text)
        val pending = alarmIntent(
            context,
            text,
            key,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )!!
        if (alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pending)
        }
        val request = OneTimeWorkRequestBuilder<ReminderWorker>()
            .setInitialDelay(delay, TimeUnit.MILLISECONDS)
            .setInputData(
                Data.Builder()
                    .putString(ReminderWorker.KEY_TEXT, text)
                    .putString(ReminderWorker.KEY_ID, key)
                    .build(),
            )
            .addTag(TAG)
            .build()
        workManager.enqueueUniqueWork(key, ExistingWorkPolicy.REPLACE, request)
        val saved = widgets
        if (saved != null) {
            runCatching { saved.addReminder(key, text, triggerAt) }
            TodayWidget.refreshAll(context)
        }
        return true
    }

    companion object {
        const val TAG = "reminder"

        fun keyFor(triggerAt: Long, text: String): String = "reminder-$triggerAt-${text.hashCode()}"

        fun alarmIntent(context: Context, text: String, key: String, flags: Int): PendingIntent? =
            PendingIntent.getBroadcast(
                context,
                key.hashCode(),
                Intent(context, ReminderReceiver::class.java)
                    .putExtra(ReminderWorker.KEY_TEXT, text)
                    .putExtra(ReminderWorker.KEY_ID, key),
                flags,
            )
    }
}

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val text = intent.getStringExtra(ReminderWorker.KEY_TEXT) ?: return
        val key = intent.getStringExtra(ReminderWorker.KEY_ID)
        ReminderWorker.notify(context, text, (key ?: text).hashCode())
        if (key != null) {
            WorkManager.getInstance(context).cancelUniqueWork(key)
        }
    }
}
