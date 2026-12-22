package com.prajanova.agent.platform.schedule

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.prajanova.agent.app.MainActivity
import com.prajanova.agent.R

class ReminderWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    override fun doWork(): Result {
        val text = inputData.getString(KEY_TEXT) ?: return Result.failure()
        val key = inputData.getString(KEY_ID)
        notify(applicationContext, text, (key ?: id.toString()).hashCode())
        if (key != null) {
            ReminderScheduler.alarmIntent(
                applicationContext,
                text,
                key,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE,
            )?.let { pending ->
                applicationContext.getSystemService(AlarmManager::class.java).cancel(pending)
                pending.cancel()
            }
        }
        return Result.success()
    }

    companion object {
        const val KEY_TEXT = "text"
        const val KEY_ID = "id"
        const val CHANNEL_ID = "reminders"

        fun notify(context: Context, text: String, id: Int) {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "Reminders", NotificationManager.IMPORTANCE_DEFAULT),
                )
            }
            val open = PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("Reminder")
                .setContentText(text)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(id, notification)
        }
    }
}
