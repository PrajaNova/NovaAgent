package com.prajanova.agent.platform.notifications

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.prajanova.agent.app.AppGraph

/**
 * Feeds [AppGraph.notices] with the notifications on the phone so NovaAgent can read them and answer through their
 * own Reply action. Only runs once the user turns on notification access in Settings. Nothing is stored on disk.
 */
class NovaNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        activeNotifications?.forEach(::take)
    }

    override fun onListenerDisconnected() = AppGraph.notices.clear()

    override fun onNotificationPosted(sbn: StatusBarNotification) = take(sbn)

    override fun onNotificationRemoved(sbn: StatusBarNotification) = AppGraph.notices.remove(sbn.key)

    private fun take(sbn: StatusBarNotification) {
        if (sbn.packageName == packageName) return
        val n = sbn.notification
        if (n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT) != 0) return
        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT))
            ?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return
        val app = runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(sbn.packageName, 0)).toString()
        }.getOrDefault(sbn.packageName)
        AppGraph.notices.add(sbn.key, sbn.packageName, app, title, text, sbn.postTime, replyFor(n, applicationContext))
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
