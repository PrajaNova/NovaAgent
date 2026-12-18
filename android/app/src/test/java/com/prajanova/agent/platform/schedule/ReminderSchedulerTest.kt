package com.prajanova.agent.platform.schedule

import android.app.AlarmManager
import android.app.NotificationManager
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ReminderSchedulerTest {
    private lateinit var ctx: Context
    private lateinit var wm: WorkManager
    private lateinit var s: ReminderScheduler
    private val now = LocalDateTime.of(2026, 12, 14, 10, 0)

    @Before fun setUp() {
        ctx = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx, Configuration.Builder().build())
        wm = WorkManager.getInstance(ctx)
        s = ReminderScheduler(ctx, wm)
    }

    @Test fun scheduleFutureSetsExactAlarmAndEnqueuesUniqueWork() {
        val at = now.plusMinutes(10)
        assertTrue(s.schedule("x", at, now))
        val triggerAt = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val alarms = shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms
        assertEquals(1, alarms.size)
        assertEquals(AlarmManager.RTC_WAKEUP, alarms[0].type)
        assertEquals(triggerAt, alarms[0].triggerAtMs)

        val infos = wm.getWorkInfosForUniqueWork(ReminderScheduler.keyFor(triggerAt, "x")).get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos[0].state)
        assertEquals(600_000L, infos[0].initialDelayMillis)
    }

    @Test fun schedulePastRejected() {
        assertFalse(s.schedule("x", now.minusMinutes(1), now))
        assertTrue(shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms.isEmpty())
        assertTrue(wm.getWorkInfosByTag(ReminderScheduler.TAG).get().isEmpty())
    }

    @Test fun receiverPostsNotificationAndCancelsWork() {
        val at = now.plusMinutes(10)
        assertTrue(s.schedule("Take pills", at, now))
        val triggerAt = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val key = ReminderScheduler.keyFor(triggerAt, "Take pills")
        val alarm = shadowOf(ctx.getSystemService(AlarmManager::class.java)).scheduledAlarms.single()
        val intent = shadowOf(alarm.operation).savedIntent

        ReminderReceiver().onReceive(ctx, intent)

        val notifications = shadowOf(ctx.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals(1, notifications.size)
        val infos = wm.getWorkInfosForUniqueWork(key).get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.CANCELLED, infos[0].state)
    }
}
