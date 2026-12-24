package com.prajanova.agent.settings

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService
import com.prajanova.agent.platform.notifications.NovaNotificationListener

/** Phone permission checks and the Settings pages NovaAgent sends the user to (moved from the Compose settings UI). */

internal fun Context.safeStartActivity(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

internal fun openAccessibilitySettings(context: Context) {
    context.safeStartActivity(
        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

internal fun openNotificationListenerSettings(context: Context) {
    context.safeStartActivity(
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

internal fun openWriteSettings(context: Context) {
    context.safeStartActivity(
        Intent(
            Settings.ACTION_MANAGE_WRITE_SETTINGS,
            Uri.fromParts("package", context.packageName, null),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

internal fun openDndAccessSettings(context: Context) {
    context.safeStartActivity(
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

internal fun openAppNotificationSettings(context: Context) {
    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (!context.safeStartActivity(intent)) {
        openAppDetailsSettings(context)
    }
}

internal fun openAppDetailsSettings(context: Context) {
    val appIntent = Intent(
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        Uri.fromParts("package", context.packageName, null),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (!context.safeStartActivity(appIntent)) {
        context.safeStartActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

internal data class PhoneControlsStatus(
    val contacts: Boolean,
    val calendar: Boolean,
    val microphone: Boolean,
    val files: Boolean,
    val showNotifications: Boolean,
    val readNotifications: Boolean,
    val screenControl: Boolean,
) {
    val notifications: Boolean get() = showNotifications && readNotifications
}

internal fun readPhoneControlsStatus(context: Context): PhoneControlsStatus = PhoneControlsStatus(
    contacts = hasPermission(context, Manifest.permission.READ_CONTACTS),
    calendar = hasPermission(context, Manifest.permission.READ_CALENDAR),
    microphone = hasPermission(context, Manifest.permission.RECORD_AUDIO),
    files = Environment.isExternalStorageManager(),
    showNotifications = hasShowNotificationsPermission(context),
    readNotifications = hasNotificationAccess(context),
    screenControl = isAccessibilityServiceEnabled(context),
)

internal fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

internal fun hasShowNotificationsPermission(
    context: Context,
    sdkInt: Int = Build.VERSION.SDK_INT,
): Boolean =
    sdkInt < Build.VERSION_CODES.TIRAMISU ||
        hasPermission(context, Manifest.permission.POST_NOTIFICATIONS)

private fun hasNotificationAccess(context: Context): Boolean {
    val target = ComponentName(context, NovaNotificationListener::class.java)
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == target }
}

internal fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    if (!enabled) return false
    val target = ComponentName(context, NovaAccessibilityService::class.java)
    val services = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    return services.split(':').any { ComponentName.unflattenFromString(it) == target }
}
