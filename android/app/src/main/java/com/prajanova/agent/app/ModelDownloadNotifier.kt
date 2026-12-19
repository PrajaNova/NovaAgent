package com.prajanova.agent.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.prajanova.agent.R
import com.prajanova.agent.core.ModelDownloadNotifier

/**
 * Posts low-importance progress notifications while a phone-brain model downloads,
 * replacing them with a ready or failed notification on completion.
 */
internal class AndroidModelDownloadNotifier(
    private val context: Context,
) : ModelDownloadNotifier {
    // Android drops a package's notifications above ~5 posts a second, which on a fast
    // download swallowed the final "ready" post; one progress update a second stays under it.
    private val lastProgressAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    override fun onProgress(modelId: String, modelName: String, bytes: Long, totalBytes: Long) {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastProgressAt[modelId]
        if (last != null && now - last < PROGRESS_INTERVAL_MS) return
        lastProgressAt[modelId] = now
        val builder = baseBuilder() ?: return
        builder
            .setContentTitle("Downloading $modelName")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
        if (totalBytes > 0L) {
            val pct = ((bytes * 100L) / totalBytes).toInt().coerceIn(0, 100)
            builder.setProgress(100, pct, false).setContentText("$pct%")
        } else {
            builder.setProgress(0, 0, true)
        }
        post(modelId, builder.build())
    }

    override fun onReady(modelId: String, modelName: String) {
        lastProgressAt.remove(modelId)
        val builder = baseBuilder() ?: return
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        post(
            modelId,
            builder
                .setContentTitle("$modelName is ready")
                .setContentIntent(open)
                .setAutoCancel(true)
                .setOngoing(false)
                .build(),
        )
    }

    override fun onFailed(modelId: String, modelName: String, reason: String) {
        lastProgressAt.remove(modelId)
        val builder = baseBuilder() ?: return
        post(
            modelId,
            builder
                .setContentTitle("$modelName download failed")
                .setContentText(reason)
                .setAutoCancel(true)
                .setOngoing(false)
                .build(),
        )
    }

    override fun onCancel(modelId: String) {
        lastProgressAt.remove(modelId)
        context.getSystemService(NotificationManager::class.java)?.cancel(modelId.hashCode())
    }

    private fun baseBuilder(): NotificationCompat.Builder? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        val nm = context.getSystemService(NotificationManager::class.java) ?: return null
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Model downloads", NotificationManager.IMPORTANCE_LOW),
            )
        }
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
    }

    private fun post(modelId: String, notification: android.app.Notification) {
        try {
            context.getSystemService(NotificationManager::class.java)?.notify(modelId.hashCode(), notification)
        } catch (_: SecurityException) {
            // Permission revoked between check and notify; silently skip.
        }
    }

    private companion object {
        const val CHANNEL_ID = "model_downloads"
        const val PROGRESS_INTERVAL_MS = 1_000L
    }
}
