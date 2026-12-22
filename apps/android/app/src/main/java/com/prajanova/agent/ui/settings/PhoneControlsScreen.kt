package com.prajanova.agent.ui.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import com.prajanova.agent.ui.chat.openManageAllFiles
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.NovaDivider
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.design.NovaColors

@Composable
internal fun PhoneControlsScreen(
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    var status by rememberPhoneControlsStatus()
    var pendingRuntimePermission by remember { mutableStateOf<Pair<String, Boolean>?>(null) }

    val runtimeLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val pending = pendingRuntimePermission
        pendingRuntimePermission = null
        status = readPhoneControlsStatus(context)
        if (granted) {
            if (pending?.first == Manifest.permission.POST_NOTIFICATIONS && !status.readNotifications) {
                openNotificationListenerSettings(context)
            }
        } else if (pending != null) {
            val (permission, wasRationale) = pending
            val nowRationale = activity?.let {
                ActivityCompat.shouldShowRequestPermissionRationale(it, permission)
            } ?: false
            if (!wasRationale && !nowRationale) {
                if (permission == Manifest.permission.POST_NOTIFICATIONS) {
                    openAppNotificationSettings(context)
                } else {
                    openAppDetailsSettings(context)
                }
            }
        }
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
                NovaDivider()
                ControlStatusRow(
                    label = "Calendar",
                    icon = GlassIcons.Calendar,
                    allowed = status.calendar,
                    onClick = { onRuntimePermissionClick(Manifest.permission.READ_CALENDAR, status.calendar) },
                )
                NovaDivider()
                ControlStatusRow(
                    label = "Microphone",
                    icon = GlassIcons.Mic,
                    allowed = status.microphone,
                    onClick = { onRuntimePermissionClick(Manifest.permission.RECORD_AUDIO, status.microphone) },
                )
                NovaDivider()
                ControlStatusRow(
                    label = "Files",
                    icon = GlassIcons.Folder,
                    allowed = status.files,
                    onClick = { openManageAllFiles(context) },
                )
                NovaDivider()
                ControlStatusRow(
                    label = "Notifications",
                    icon = GlassIcons.Notifications,
                    allowed = status.notifications,
                    onClick = {
                        if (!status.showNotifications) {
                            onRuntimePermissionClick(Manifest.permission.POST_NOTIFICATIONS, allowed = false)
                        } else {
                            openNotificationListenerSettings(context)
                        }
                    },
                )
                NovaDivider()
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
        valueColor = if (allowed) NovaColors.accent else NovaColors.onSurfaceVariant,
        onClick = onClick,
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
