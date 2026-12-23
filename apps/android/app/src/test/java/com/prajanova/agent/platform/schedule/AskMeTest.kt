package com.prajanova.agent.platform.schedule

import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.nova_ffi.Decision

@RunWith(RobolectricTestRunner::class)
class AskMeTest {
    private val created = 1_000_000L
    private val p = AskMePayload(3, "whatsapp.send", "Mom", "Goodnight Mom", null, created)

    private fun tap(nowMs: Long, lastRun: Long? = created, decide: (String, String) -> Decision = { _, _ -> Decision.RUN }): Pair<String, Int> = runBlocking {
        var sends = 0
        val text = handleAskMeTap(p, nowMs, currentRun = { lastRun }, decide = decide) { sends++; "sent" }
        text to sends
    }

    @Test fun tapSendsSavedAction() = assertEquals("sent" to 1, tap(created + 60_000))

    @Test fun staleAfter12Hours() {
        assertEquals("sent" to 1, tap(created + 43_200_000))
        assertEquals(ASK_ME_EXPIRED to 0, tap(created + 43_200_001))
    }

    @Test fun staleAfterNextRun() {
        assertEquals(ASK_ME_EXPIRED to 0, tap(created + 1, lastRun = created + 1))
        assertEquals(ASK_ME_EXPIRED to 0, tap(created + 1, lastRun = null)) // rule deleted
    }

    @Test fun tapRefusesOtherAction() =
        assertEquals(ASK_ME_REFUSED to 0, tap(created + 1, decide = { _, _ -> Decision.REFUSE }))

    @Test fun payloadSurvivesTheIntent() {
        val ctx = ApplicationProvider.getApplicationContext<android.app.Application>()
        val b = NotificationCompat.Builder(ctx, "x")
        AskMeReceiver.addSendAction(ctx, b, p)
        val action = b.build().actions.single()
        assertEquals("Send", action.title)
        val intent: Intent = org.robolectric.Shadows.shadowOf(action.actionIntent).savedIntent
        assertEquals(p, AskMeReceiver.payload(intent))
        assertTrue(AskMeReceiver.payload(Intent("other")) == null)
    }
}
