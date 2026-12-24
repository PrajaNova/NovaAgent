package com.prajanova.agent.platform.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.host.apptools.notifications.NoticeStore
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/**
 * Feeds [AppGraph.notices] with the notifications on the phone so NovaAgent can read them and answer through their
 * own Reply action. Only runs once the user turns on notification access in Settings. Nothing is stored on disk.
 */
class NovaNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        activeNotifications?.forEach { take(it) }
    }

    override fun onListenerDisconnected() = AppGraph.notices.clear()

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (!take(sbn)) return
        // Only a newly posted message may fire a rule, never what was already there when the listener connected.
        val id = AppGraph.notices.idFor(sbn.key) ?: return
        val extras = sbn.notification.extras
        AppGraph.ruleMatcher.onPosted(
            pkg = sbn.packageName,
            title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty(),
            isGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION),
            noticeId = id,
            hhmm = LocalTime.now().format(HHMM),
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = AppGraph.notices.remove(sbn.key)

    /** Keeps [sbn] in [AppGraph.notices]; false when it is skipped. */
    private fun take(sbn: StatusBarNotification): Boolean {
        if (sbn.packageName == packageName) return false
        val n = sbn.notification
        if (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return false
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return false
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        AppGraph.notices.add(
            sbn.key,
            sbn.packageName,
            app,
            title,
            text,
            sbn.postTime,
            messageHistory(n),
            replyFor(n, applicationContext),
        )
        return true
    }

    internal fun messageHistory(n: Notification): List<String> {
        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val messages = style?.messages ?: return emptyList()
        val me = style.user.name?.toString()?.trim()?.ifEmpty { null } ?: "Me"
        return messages.mapNotNull { m ->
            val body = m.text?.toString()?.trim()?.ifEmpty { null } ?: return@mapNotNull null
            val sender = m.person?.name?.toString()?.trim()?.ifEmpty { null } ?: me
            "$sender: $body"
        }.takeLast(NoticeStore.MAX_HISTORY)
    }

    private fun replyFor(n: Notification, ctx: Context): ((String) -> Boolean)? {
        val action = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true } ?: return null
        val input = action.remoteInputs.first { it.allowFreeFormInput }
        val send = action.actionIntent ?: return null
        return { message ->
            val intent = Intent()
            RemoteInput.addResultsToIntent(
                arrayOf(input), intent, Bundle().apply { putCharSequence(input.resultKey, message) },
            )
            try {
                send.send(ctx, 0, intent)
                true
            } catch (_: PendingIntent.CanceledException) {
                false
            }
        }
    }
}

private val HHMM = DateTimeFormatter.ofPattern("HH:mm")
