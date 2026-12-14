package dev.draco.launcher.agent

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.draco.launcher.AppGraph
import dev.draco.launcher.MainActivity
import dev.draco.launcher.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps agent turns alive while Draco is in the background
 * (for example when the agent opens another app). Runs while [AgentEngine.activeTurns] is non-empty.
 * Its notification's "Stop" action cancels every running turn.
 */
class AgentService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watcher: Job? = null
    @Volatile private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val turns = activeTurns()
        if (intent?.action == ACTION_STOP) {
            scope.launch { stopAll() }
        } else if (!enterForeground()) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // The turn may already have ended before this start arrived.
        if (turns.value.isEmpty() && stopSelfResult(startId)) return START_NOT_STICKY
        if (watcher?.isActive != true) {
            watcher = scope.launch {
                turns.collect { active ->
                    // stopSelf(id) is ignored if a newer start arrived; keep watching then.
                    if (active.isEmpty() && stopSelfResult(lastStartId)) cancel()
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun enterForeground(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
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
                NotificationChannel(CHANNEL_ID, "Agent activity", NotificationManager.IMPORTANCE_LOW),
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
            Intent(this, AgentService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Draco is working")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    companion object {
        private const val TAG = "DracoAgentService"
        private const val CHANNEL_ID = "agent_work"
        private const val NOTIFICATION_ID = 4201
        const val ACTION_STOP = "dev.draco.launcher.agent.STOP"

        private val DEFAULT_ACTIVE_TURNS: () -> StateFlow<Set<Long>> = { AppGraph.agentEngine.activeTurns }
        private val DEFAULT_STOP_ALL: suspend () -> Unit = { AppGraph.agentEngine.cancelAll() }

        /** Running turn ids; swapped in tests. */
        @VisibleForTesting
        internal var activeTurns: () -> StateFlow<Set<Long>> = DEFAULT_ACTIVE_TURNS

        /** Cancels every running turn (the notification's Stop action); swapped in tests. */
        @VisibleForTesting
        internal var stopAll: suspend () -> Unit = DEFAULT_STOP_ALL

        @VisibleForTesting
        internal fun resetSources() {
            activeTurns = DEFAULT_ACTIVE_TURNS
            stopAll = DEFAULT_STOP_ALL
        }

        /** Starts the service (once per turn); a no-op when Android refuses (for example from the background). */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, AgentService::class.java))
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(TAG, "Can't start agent service now", e)
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Can't start agent service now", e)
            }
        }
    }
}
