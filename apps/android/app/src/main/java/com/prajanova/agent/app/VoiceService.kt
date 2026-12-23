package com.prajanova.agent.app

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.prajanova.agent.R

/**
 * Foreground service of type `microphone` that keeps the bubble conversation listening after
 * NovaAgent moves to the background. Started inside the bubble tap and stopped when the
 * conversation ends or the notification's "Stop" action is tapped.
 */
class VoiceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            AppGraph.bubbleControllerIfCreated()?.stop()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        val ok = enterForeground()
        Log.i(TAG, "startForeground=${if (ok) "ok" else "failed"}")
        if (!ok) stopSelf(startId)
        return START_NOT_STICKY
    }

    private fun enterForeground(): Boolean = try {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        true
    } catch (e: ForegroundServiceStartNotAllowedException) {
        Log.w(TAG, "Foreground start not allowed", e)
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Foreground start refused", e)
        false
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(TITLE_LISTENING)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, ACTION_STOP_LABEL, stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val TAG = "NovaVoiceService"
        private const val CHANNEL_ID = "voice_conversation"
        private const val CHANNEL_NAME = "Voice listening"
        private const val NOTIFICATION_ID = 4202
        private const val TITLE_LISTENING = "NovaAgent is listening"
        private const val ACTION_STOP_LABEL = "Stop"
        const val ACTION_STOP = "com.prajanova.agent.voice.STOP"

        /** Starts the microphone foreground service; logs and no-ops if Android refuses. */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, VoiceService::class.java))
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Can't start the voice service now", e)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Can't start the voice service now", e)
            }
        }

        /** Stops the microphone foreground service if running. */
        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
