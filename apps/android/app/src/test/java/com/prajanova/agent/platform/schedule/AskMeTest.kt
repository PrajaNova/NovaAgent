package com.prajanova.agent.platform.schedule

import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.async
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

    private fun tap(
        nowMs: Long,
        lastRun: Long? = created,
        lastResult: String = "waiting for your tap",
        savedKey: String? = "whatsapp.send",
        decide: (String, String) -> Decision = { k, saved -> if (k == saved) Decision.RUN else Decision.REFUSE },
    ): Pair<String, Int> = runBlocking {
        var sends = 0
        val rule = lastRun?.let { AskMeRule(it, lastResult, savedKey) }
        val text = handleAskMeTap(p, nowMs, current = { rule }, decide = decide) { sends++; "sent" }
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

    @Test fun tapChecksTheRulesSavedAction() {
        var asked: Pair<String, String>? = null
        tap(created + 1, savedKey = "notifications.reply", decide = { k, saved -> asked = k to saved; Decision.REFUSE })
        assertEquals("whatsapp.send" to "notifications.reply", asked)
        assertEquals(ASK_ME_REFUSED to 0, tap(created + 1, savedKey = "notifications.reply"))
        assertEquals(ASK_ME_REFUSED to 0, tap(created + 1, savedKey = null))
    }

    @Test fun sentRunIsNotSentAgain() {
        assertEquals(ASK_ME_ALREADY_SENT to 0, tap(created + 1, lastResult = "sent"))
        assertEquals("sent" to 1, tap(created + 1, lastResult = "failed: phone was locked")) // a failed send may be retried
    }

    @Test fun twoTapsAtOnceSendOnce() = runBlocking {
        val rule = AskMeRule(created, "waiting for your tap", "whatsapp.send")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        var sends = 0
        val first = async {
            handleAskMeTap(p, created + 1, current = { rule }, decide = { _, _ -> Decision.RUN }) { sends++; gate.await(); "sent" }
        }
        while (sends == 0) kotlinx.coroutines.yield()
        val second = handleAskMeTap(p, created + 1, current = { rule }, decide = { _, _ -> Decision.RUN }) { sends++; "sent" }
        gate.complete(Unit)
        assertEquals(ASK_ME_ALREADY_SENT, second)
        assertEquals("sent", first.await())
        assertEquals(1, sends)
    }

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
