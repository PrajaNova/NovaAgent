package com.prajanova.agent.platform.schedule

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.prajanova.agent.R
import com.prajanova.agent.app.MainActivity
import com.prajanova.agent.core.ScheduledTask

/** Posts what a rule run did. Sends are quiet (low importance) so nothing rings at night, but nothing goes out unseen. */
class AndroidRulePoster(private val ctx: Context) : RulePoster {
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    init {
        nm.createNotificationChannel(NotificationChannel(TaskWorker.CHANNEL_ID, "Scheduled tasks", NotificationManager.IMPORTANCE_DEFAULT))
        nm.createNotificationChannel(NotificationChannel(SENDS_CHANNEL_ID, "Rules: sent and waiting for you", NotificationManager.IMPORTANCE_LOW))
    }

    override fun sent(rule: ScheduledTask, contact: String, text: String) =
        show(rule, SENDS_CHANNEL_ID, "Sent to $contact", text)

    override fun answer(rule: ScheduledTask, text: String) =
        show(rule, TaskWorker.CHANNEL_ID, rule.request.ifEmpty { rule.describe }, text)

    override fun askMe(rule: ScheduledTask, actionText: String, payload: AskMePayload) {
        val builder = builder(SENDS_CHANNEL_ID, "NovaAgent", actionText)
        AskMeReceiver.addSendAction(ctx, builder, payload)
        nm.notify(TAG, rule.id.toInt(), builder.build())
    }

    override fun failed(rule: ScheduledTask, why: String) {
        val title = when {
            rule.actionKey != null && rule.action == "agent" -> "Couldn't send to ${rule.deliver}"
            rule.actionKey != null -> "Couldn't send to ${rule.contact}"
            else -> "Couldn't do: ${rule.request}"
        }
        show(rule, TaskWorker.CHANNEL_ID, title, "${why.replaceFirstChar(Char::uppercaseChar)}. ${rule.describe}")
    }

    private fun show(rule: ScheduledTask, channel: String, title: String, text: String) =
        nm.notify(TAG, rule.id.toInt(), builder(channel, title, text).build())

    private fun builder(channel: String, title: String, text: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            ctx,
            0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(ctx, channel)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setAutoCancel(true)
    }

    companion object {
        const val TAG = "task"
        const val SENDS_CHANNEL_ID = "rule_sends"
    }
}
