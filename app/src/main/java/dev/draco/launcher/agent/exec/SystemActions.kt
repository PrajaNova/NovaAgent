package dev.draco.launcher.agent.exec

import android.annotation.SuppressLint
import android.content.Context

/** System-level actions that have no public API. Only the notification shade for now. */
class SystemActions(context: Context) {
    private val ctx = context.applicationContext

    /**
     * Opens the notification shade via the hidden `StatusBarManager.expandNotificationsPanel`
     * (needs `EXPAND_STATUS_BAR`). Returns false if the platform blocks or lacks it.
     */
    @SuppressLint("WrongConstant")
    fun expandNotifications(): Boolean = try {
        val statusBar = ctx.getSystemService("statusbar")
        if (statusBar == null) {
            false
        } else {
            statusBar.javaClass.getMethod("expandNotificationsPanel").invoke(statusBar)
            true
        }
    } catch (_: Throwable) {
        false
    }
}
