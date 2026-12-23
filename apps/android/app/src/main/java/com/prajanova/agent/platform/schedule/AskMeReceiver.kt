package com.prajanova.agent.platform.schedule

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import com.prajanova.agent.R
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.CoreHolder
import java.time.LocalDateTime
import kotlinx.coroutines.launch
import uniffi.nova_ffi.Decision

const val ASK_ME_EXPIRED = "This expired. Open NovaAgent to send it."
const val ASK_ME_REFUSED = "I can't do that from here."
private const val ASK_ME_TTL_MS = 12 * 60 * 60 * 1000L

/**
 * The Send button of an "ask me first" rule notification (owner decision 2026-12-24). The tap is the user's yes for
 * exactly the saved action, once. It goes stale after 12 hours, or once the rule has run again. Returns the text to
 * show when nothing was sent, or what [send] returned.
 */
suspend fun handleAskMeTap(
    p: AskMePayload,
    nowMs: Long,
    currentRun: (Long) -> Long?,
    decide: (String, String) -> Decision = CoreHolder::decideAskMeTap,
    send: suspend (AskMePayload) -> String,
): String {
    val lastRun = currentRun(p.ruleId) ?: return ASK_ME_EXPIRED // rule deleted
    if (nowMs - p.createdMs > ASK_ME_TTL_MS || lastRun > p.createdMs) return ASK_ME_EXPIRED
    if (decide(p.actionKey, p.actionKey) != Decision.RUN) return ASK_ME_REFUSED
    return send(p)
}

/** Sends an "ask me first" run after the user's tap, from the notification or the rule's history. Returns its result. */
suspend fun sendAskMe(context: Context, p: AskMePayload): String {
    val scheduler = AppGraph.taskScheduler
    val rule = scheduler.get(p.ruleId)
    val poster = AndroidRulePoster(context)
    val text = handleAskMeTap(p, System.currentTimeMillis(), currentRun = { rule?.lastRunMs }) { payload ->
        val runner = RuleRunner(
            tools = AppGraph.toolExecutor,
            notices = AppGraph.notices,
            brain = AppGraph.unattendedBrain,
            isLocked = { AppGraph.isKeyguardLocked(context) },
            post = poster,
            agent = { "" },
        )
        val result = runner.deliver(rule!!, payload.actionKey, payload.contact, payload.text, payload.noticeId, LocalDateTime.now())
        scheduler.recordRun(rule.id, result.record, result.detail, atMs = payload.createdMs)
        result.record
    }
    if (text == ASK_ME_EXPIRED || text == ASK_ME_REFUSED) {
        rule?.let { poster.failed(it, text.trimEnd('.')) }
    }
    return text
}

/** Receives the Send tap. Android asks for the unlock first ([NotificationCompat.Action.Builder.setAuthenticationRequired]). */
class AskMeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val p = payload(intent) ?: return
        val pending = goAsync()
        AppGraph.bgScope.launch {
            try {
                sendAskMe(context, p)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val ACTION_SEND = "com.prajanova.agent.schedule.ASK_ME_SEND"

        fun addSendAction(ctx: Context, builder: NotificationCompat.Builder, p: AskMePayload) {
            val intent = Intent(ctx, AskMeReceiver::class.java)
                .setAction(ACTION_SEND)
                // Unique per run, so an older notification's button can't carry a newer payload.
                .setData(Uri.parse("nova-askme:${p.ruleId}/${p.createdMs}"))
                .putExtra("rule", p.ruleId)
                .putExtra("key", p.actionKey)
                .putExtra("contact", p.contact)
                .putExtra("text", p.text)
                .putExtra("notice", p.noticeId ?: -1)
                .putExtra("created", p.createdMs)
            val pi = PendingIntent.getBroadcast(ctx, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            builder.addAction(
                NotificationCompat.Action.Builder(R.drawable.ic_notification, "Send", pi)
                    .setAuthenticationRequired(true)
                    .build(),
            )
        }

        fun payload(intent: Intent): AskMePayload? {
            if (intent.action != ACTION_SEND) return null
            return AskMePayload(
                ruleId = intent.getLongExtra("rule", 0).takeIf { it > 0 } ?: return null,
                actionKey = intent.getStringExtra("key") ?: return null,
                contact = intent.getStringExtra("contact") ?: return null,
                text = intent.getStringExtra("text") ?: return null,
                noticeId = intent.getIntExtra("notice", -1).takeIf { it >= 0 },
                createdMs = intent.getLongExtra("created", 0),
            )
        }
    }
}
