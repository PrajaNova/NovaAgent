package com.prajanova.agent.ui.settings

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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService
import com.prajanova.agent.platform.notifications.NovaNotificationListener
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.NovaSwitch
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

@Composable
internal fun SettingsCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer),
        content = content,
    )
}

@Composable
internal fun SettingsSectionLabel(
    title: String,
    modifier: Modifier = Modifier,
) {
    Text(
        text = title,
        style = NovaType.labelLg,
        color = NovaColors.onSurfaceVariant,
        modifier = modifier
            .padding(horizontal = 4.dp)
            .semantics { heading() },
    )
}

@Composable
internal fun SettingsRow(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leadingIcon: ImageVector? = null,
    trailingIcon: ImageVector? = GlassIcons.ChevronRight,
    valueText: String? = null,
    valueColor: Color = NovaColors.onSurfaceVariant,
    valueStyle: TextStyle = NovaType.labelLg,
    subtitleMaxLines: Int = 1,
    destructive: Boolean = false,
    enabled: Boolean = true,
) {
    val labelColor = if (destructive) NovaColors.destructive else NovaColors.onSurface
    val leadingTint = if (destructive) NovaColors.destructive else NovaColors.onSurfaceVariant
    val trailingTint = if (destructive) NovaColors.destructive else NovaColors.onSurfaceVariant
    Row(
        modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).padding(end = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (leadingIcon != null) {
                Icon(
                    leadingIcon,
                    contentDescription = null,
                    tint = leadingTint,
                    modifier = Modifier.size(18.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = NovaType.bodyMd,
                    color = labelColor,
                )
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = NovaType.bodySm,
                        color = NovaColors.onSurfaceVariant,
                        maxLines = subtitleMaxLines,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (valueText != null) {
                Text(
                    text = valueText,
                    style = valueStyle,
                    color = valueColor,
                )
            }
            if (trailingIcon != null) {
                Icon(
                    trailingIcon,
                    contentDescription = null,
                    tint = trailingTint,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

@Composable
internal fun SettingsToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    enabled: Boolean = true,
    subtitle: String? = null,
    subtitleColor: Color = NovaColors.onSurfaceVariant,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .padding(horizontal = 24.dp, vertical = if (subtitle != null) 8.dp else 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = label,
                style = NovaType.bodyMd,
                color = NovaColors.onSurface,
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = NovaType.labelSm,
                    color = subtitleColor,
                )
            }
        }
        NovaSwitch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            contentDescription = label,
            enabled = enabled,
        )
    }
}

@Composable
internal fun <T> SettingsRadioMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.heightIn(max = 320.dp),
        scrollState = rememberScrollState(),
        offset = DpOffset(0.dp, 4.dp),
        shape = CardCornerShape,
        containerColor = NovaColors.surfaceContainerHigh,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = null,
    ) {
        for (option in options) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = 48.dp)
                    .selectable(
                        selected = option == selected,
                        role = Role.RadioButton,
                        onClick = {
                            onDismiss()
                            if (option != selected) onSelect(option)
                        },
                    )
                    .padding(horizontal = 20.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                    if (option == selected) {
                        Icon(
                            GlassIcons.Check,
                            contentDescription = null,
                            tint = NovaColors.onSurface,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                Text(
                    text = label(option),
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                )
            }
        }
    }
}

@Composable
internal fun HeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(
        Modifier
            .size(48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = contentDescription,
            tint = NovaColors.onSurface,
            modifier = Modifier.size(20.dp),
        )
    }
}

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

@Composable
internal fun rememberPhoneControlsStatus(): MutableState<PhoneControlsStatus> {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val status = remember(context) { mutableStateOf(readPhoneControlsStatus(context)) }
    DisposableEffect(lifecycleOwner, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                status.value = readPhoneControlsStatus(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    return status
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
