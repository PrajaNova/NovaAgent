package dev.draco.launcher.ui.settings

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.draco.launcher.agent.DracoAccessibilityService
import dev.draco.launcher.agent.DracoNotificationListener
import dev.draco.launcher.ui.chat.openManageAllFiles
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.DracoDivider
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import dev.draco.launcher.ui.theme.DracoColors

private data class PhoneControlsStatus(
    val contacts: Boolean,
    val calendar: Boolean,
    val microphone: Boolean,
    val files: Boolean,
    val notifications: Boolean,
    val screenControl: Boolean,
)

@Composable
internal fun PhoneControlsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    var status by remember(context) { mutableStateOf(readPhoneControlsStatus(context)) }
    var pendingRuntimePermission by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingRuntimePermission
        pendingRuntimePermission = null
        status = readPhoneControlsStatus(context)
        if (!granted && pending != null) {
            val (permission, wasRationale) = pending
            val nowRationale = activity?.let {
                ActivityCompat.shouldShowRequestPermissionRationale(it, permission)
            } ?: false
            if (!wasRationale && !nowRationale) {
                openAppDetailsSettings(context)
            }
        }
    }

    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status = readPhoneControlsStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    fun onRuntimePermissionClick(permission: String, allowed: Boolean) {
        if (allowed) {
            openAppDetailsSettings(context)
        } else {
            val wasRationale = activity?.let {
                ActivityCompat.shouldShowRequestPermissionRationale(it, permission)
            } ?: false
            pendingRuntimePermission = permission to wasRationale
            runtimeLauncher.launch(permission)
        }
    }

    ModelsScaffold {
        ModelsHeader(title = "Phone controls", onBack = onBack)

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard {
                ControlStatusRow(
                    label = "Contacts",
                    icon = GlassIcons.Contacts,
                    allowed = status.contacts,
                    onClick = { onRuntimePermissionClick(Manifest.permission.READ_CONTACTS, status.contacts) },
                )
                DracoDivider()
                ControlStatusRow(
                    label = "Calendar",
                    icon = GlassIcons.Calendar,
                    allowed = status.calendar,
                    onClick = { onRuntimePermissionClick(Manifest.permission.READ_CALENDAR, status.calendar) },
                )
                DracoDivider()
                ControlStatusRow(
                    label = "Microphone",
                    icon = GlassIcons.Mic,
                    allowed = status.microphone,
                    onClick = { onRuntimePermissionClick(Manifest.permission.RECORD_AUDIO, status.microphone) },
                )
                DracoDivider()
                ControlStatusRow(
                    label = "Files",
                    icon = GlassIcons.Folder,
                    allowed = status.files,
                    onClick = { openManageAllFiles(context) },
                )
                DracoDivider()
                ControlStatusRow(
                    label = "Notifications",
                    icon = GlassIcons.Notifications,
                    allowed = status.notifications,
                    onClick = { openNotificationListenerSettings(context) },
                )
                DracoDivider()
                ControlStatusRow(
                    label = "Screen control",
                    icon = GlassIcons.TouchApp,
                    allowed = status.screenControl,
                    onClick = { openAccessibilitySettings(context) },
                )
            }
        }
    }
}

@Composable
private fun ControlStatusRow(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    allowed: Boolean,
    onClick: () -> Unit,
) {
    SettingsRow(
        label = label,
        leadingIcon = icon,
        valueText = if (allowed) "Allowed" else "Off",
        valueColor = if (allowed) DracoColors.accent else DracoColors.onSurfaceVariant,
        onClick = onClick,
    )
}

private fun readPhoneControlsStatus(context: Context): PhoneControlsStatus = PhoneControlsStatus(
    contacts = hasPermission(context, Manifest.permission.READ_CONTACTS),
    calendar = hasPermission(context, Manifest.permission.READ_CALENDAR),
    microphone = hasPermission(context, Manifest.permission.RECORD_AUDIO),
    files = Environment.isExternalStorageManager(),
    notifications = hasNotificationAccess(context),
    screenControl = isAccessibilityServiceEnabled(context),
)

private fun hasPermission(context: Context, permission: String): Boolean =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun hasNotificationAccess(context: Context): Boolean {
    val target = ComponentName(context, DracoNotificationListener::class.java)
    val enabled = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
    return enabled.split(':').any { ComponentName.unflattenFromString(it) == target }
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    val enabled = Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    if (!enabled) return false
    val target = ComponentName(context, DracoAccessibilityService::class.java)
    val services = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    return services.split(':').any { ComponentName.unflattenFromString(it) == target }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
