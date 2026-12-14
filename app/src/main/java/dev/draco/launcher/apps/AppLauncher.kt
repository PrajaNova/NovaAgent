package dev.draco.launcher.apps

import android.content.Context
import android.content.Intent
import android.content.ComponentName
import android.content.pm.LauncherApps
import android.net.Uri
import android.os.UserHandle
import android.os.UserManager
import android.provider.Settings

class AppLauncher(context: Context) {
    private val ctx = context.applicationContext
    private val launcherApps = ctx.getSystemService(LauncherApps::class.java)
    private val userManager = ctx.getSystemService(UserManager::class.java)

    private fun userOf(app: AppEntry): UserHandle? = userManager.getUserForSerialNumber(app.userSerial)

    fun launch(app: AppEntry) {
        val user = userOf(app) ?: return
        try {
            launcherApps.startMainActivity(ComponentName(app.packageName, app.activityName), user, null, null)
        } catch (_: Exception) {
        }
    }

    fun openInfo(app: AppEntry) {
        val user = userOf(app) ?: return
        try {
            launcherApps.startAppDetailsActivity(ComponentName(app.packageName, app.activityName), user, null, null)
        } catch (_: Exception) {
        }
    }

    fun uninstall(app: AppEntry) {
        val intent = Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try { ctx.startActivity(intent) } catch (_: Exception) {}
    }
}
