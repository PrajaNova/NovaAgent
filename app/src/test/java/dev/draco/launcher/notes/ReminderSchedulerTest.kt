package dev.draco.launcher.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReminderSchedulerTest {
    private lateinit var wm: WorkManager
    private lateinit var s: ReminderScheduler
    private val now = LocalDateTime.of(2026, 12, 14, 10, 0)

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        WorkManagerTestInitHelper.initializeTestWorkManager(ctx, Configuration.Builder().build())
        wm = WorkManager.getInstance(ctx)
        s = ReminderScheduler(wm)
    }

    @Test fun scheduleFutureEnqueues() {
        assertTrue(s.schedule("x", now.plusMinutes(10), now))
        val infos = wm.getWorkInfosByTag(ReminderScheduler.TAG).get()
        assertEquals(1, infos.size)
        assertEquals(WorkInfo.State.ENQUEUED, infos[0].state)
        assertEquals(600_000L, infos[0].initialDelayMillis)
    }

    @Test fun schedulePastRejected() {
        assertFalse(s.schedule("x", now.minusMinutes(1), now))
        assertTrue(wm.getWorkInfosByTag(ReminderScheduler.TAG).get().isEmpty())
    }
}
