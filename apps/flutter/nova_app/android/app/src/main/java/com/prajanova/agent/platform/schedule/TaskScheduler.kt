package com.prajanova.agent.platform.schedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.prajanova.agent.app.AppGraph
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.RunRecord
import uniffi.nova_ffi.TasksStore
import com.prajanova.agent.core.ScheduledTask

/**
 * Keeps one alarm per [ScheduledTask], always for its next run. An alarm rather than WorkManager's own delay: a phone
 * left alone overnight holds WorkManager jobs back for hours.
 */
class TaskScheduler(private val context: Context, private val store: TasksStore, private val clock: () -> LocalDateTime) {
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private val changes = MutableStateFlow(0L)

    /** Enabled rules started by a message, for the notification listener; refreshed after every change. */
    @Volatile var messageRules: List<ScheduledTask> = emptyList()
        private set

    private suspend fun refreshMessageRules() {
        messageRules = withContext(Dispatchers.IO) { store.all().map(ScheduledTask::from).filter { it.enabled && !it.isTimed } }
    }

    val tasks: Flow<List<ScheduledTask>> = changes.map {
        withContext(Dispatchers.IO) { store.all().map(ScheduledTask::from) }
    }

    suspend fun get(id: Long): ScheduledTask? = withContext(Dispatchers.IO) {
        store.get(id)?.let(ScheduledTask::from)
    }

    suspend fun add(task: ScheduledTask): Long = withContext(NonCancellable) {
        val id = withContext(Dispatchers.IO) {
            store.insert(task.toRecord())
        }
        changes.update { it + 1 }
        refreshMessageRules()
        arm(task.copy(id = id))
        id
    }

    // Closing the caller's screen after the DB write must not cancel updating or cancelling the alarm.
    suspend fun update(task: ScheduledTask) = withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            store.update(task.toRecord())
        }
        changes.update { it + 1 }
        refreshMessageRules()
        arm(task)
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) = withContext(NonCancellable) {
        withContext(Dispatchers.IO) { store.setEnabled(id, enabled) }
        changes.update { it + 1 }
        refreshMessageRules()
        get(id)?.let(::arm)
    }

    suspend fun delete(id: Long) = withContext(NonCancellable) {
        withContext(Dispatchers.IO) { store.delete(id) }
        changes.update { it + 1 }
        refreshMessageRules()
        alarms.cancel(alarmIntent(id))
    }

    /** Saves when [id] ran and how it went ("sent", "failed: phone was locked"), with [text] for its history. */
    suspend fun recordRun(id: Long, result: String, text: String = "", atMs: Long = System.currentTimeMillis()) = withContext(NonCancellable) {
        withContext(Dispatchers.IO) { store.recordRun(id, atMs, result, text) }
        changes.update { it + 1 }
    }

    /** [id]'s past runs, oldest first (the last 30), refreshed after every change. */
    fun runs(id: Long): Flow<List<RunRecord>> = changes.map { withContext(Dispatchers.IO) { store.runs(id) } }

    /** Runs the task once, now; its schedule stays. A run already going on isn't started twice. */
    fun runNow(id: Long) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "task_$id",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<TaskWorker>()
                .setInputData(workDataOf(TaskWorker.KEY_ID to id))
                // Expedited jobs may run, and use the network, while the phone is dozing.
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
    }

    /** Runs message rule [id] for the notification [noticeId] that fired it. A run already going on isn't started twice. */
    fun runForMessage(id: Long, noticeId: Int) {
        WorkManager.getInstance(context).enqueueUniqueWork(
            "rule_$id",
            ExistingWorkPolicy.KEEP,
            OneTimeWorkRequestBuilder<TaskWorker>()
                .setInputData(workDataOf(TaskWorker.KEY_ID to id, TaskWorker.KEY_NOTICE to noticeId))
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build(),
        )
    }

    /** Alarms are lost on reboot and force-stop, and a new time zone moves them; safe to call at any time. */
    suspend fun armAll() {
        tasks.first().forEach(::arm)
        refreshMessageRules()
    }

    private fun arm(task: ScheduledTask) {
        if (!task.enabled || !task.isTimed) {
            alarms.cancel(alarmIntent(task.id))
            return
        }
        val at = task.nextRun(clock()).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        if (alarms.canScheduleExactAlarms()) {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(task.id))
        } else {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarmIntent(task.id))
        }
    }

    private fun alarmIntent(id: Long): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        // The id is in the data URI because extras don't tell PendingIntents apart.
        Intent(context, TaskAlarmReceiver::class.java).setAction(ACTION_RUN).setData(Uri.parse("nova-task:$id")),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val ACTION_RUN = "com.prajanova.agent.schedule.RUN"
    }
}

/** Starts a due task. Also receives boot and clock changes, after which every alarm is set again. */
class TaskAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val run = intent.action == TaskScheduler.ACTION_RUN
        val id = if (run) intent.data?.schemeSpecificPart?.toLongOrNull() ?: return else null
        val pending = goAsync()
        AppGraph.bgScope.launch {
            try {
                AppGraph.taskScheduler.armAll()
                if (id != null) AppGraph.taskScheduler.runNow(id)
            } finally {
                pending.finish()
            }
        }
    }
}
