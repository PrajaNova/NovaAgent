package com.prajanova.agent.agent

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class TurnServiceTest {
    private val turns = MutableStateFlow<Set<Long>>(emptySet())
    private val awaiting = MutableStateFlow(false)
    private var stopCalls = 0

    @Before fun setUp() {
        TurnService.activeTurns = { turns }
        TurnService.awaitingApproval = { awaiting }
        TurnService.stopAll = { stopCalls++ }
    }

    @After fun tearDown() {
        TurnService.resetSources()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun stopsItselfWhenNoTurnIsActive() {
        val service = Robolectric.buildService(TurnService::class.java, Intent()).create().startCommand(0, 1).get()
        idle()
        assertTrue(shadowOf(service).isStoppedBySelf)
    }

    @Test fun showsWorkingNotificationWhileTurnActiveThenStops() {
        turns.value = setOf(1L)
        val service = Robolectric.buildService(TurnService::class.java, Intent()).create().startCommand(0, 1).get()
        idle()
        val shadow = shadowOf(service)
        assertFalse(shadow.isStoppedBySelf)
        val n = shadow.lastForegroundNotification
        assertEquals("NovaAgent is replying", n.extras.getString(Notification.EXTRA_TITLE))
        assertEquals("Stop", n.actions.single().title.toString())

        turns.value = emptySet()
        idle()
        assertTrue(shadow.isStoppedBySelf)
    }

    @Test fun stopActionCancelsAllTurns() {
        turns.value = setOf(1L)
        Robolectric.buildService(TurnService::class.java, Intent().setAction(TurnService.ACTION_STOP))
            .create()
            .startCommand(0, 1)
        idle()
        assertEquals(1, stopCalls)
    }

    @Test fun notificationAsksForApprovalWhileToolCardWaits() {
        turns.value = setOf(1L)
        Robolectric.buildService(TurnService::class.java, Intent()).create().startCommand(0, 1)
        idle()
        val nm = RuntimeEnvironment.getApplication().getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        fun title() = shadowOf(nm).getNotification(TurnService.NOTIFICATION_ID).extras.getString(Notification.EXTRA_TITLE)

        awaiting.value = true
        idle()
        assertEquals("NovaAgent needs your approval", title())

        awaiting.value = false
        idle()
        assertEquals("NovaAgent is replying", title())
    }
}
