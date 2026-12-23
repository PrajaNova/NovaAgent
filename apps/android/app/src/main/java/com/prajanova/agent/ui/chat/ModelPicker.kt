package com.prajanova.agent.ui.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.downloadBytes
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.core.formatModelSize
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

/** Dropdown menu under the top bar title: ready on-phone models and per-model settings. */
@Composable
internal fun ModelPickerMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    phoneBrain: PhoneBrainSettings,
    settings: LauncherSettings = LauncherSettings(),
    chatBrain: String = ChatStore.BRAIN_PHONE,
    onUsePhone: () -> Unit = {},
    onUseHosted: () -> Unit = {},
    replyRunning: Boolean,
    onOpenModelSettings: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.width(288.dp),
        offset = DpOffset(0.dp, 4.dp),
        shape = RoundedCornerShape(28.dp),
        containerColor = NovaColors.surfaceContainer,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = null,
    ) {
        val rows by phoneBrain.rows.collectAsState()
        val notice by phoneBrain.notice.collectAsState()
        val readyModels = rows.filter { it.row == ModelRow.Ready }
        val hostedConnected = settings.hostedUrl.isNotBlank() && settings.hostedModel.isNotBlank()
        val hostedActive = hostedConnected && chatBrain == ChatStore.BRAIN_HOSTED

        for (row in readyModels) {
            ModelOptionRow(
                name = row.model.name,
                subtitle = row.model.downloadBytes?.let(::formatModelSize),
                active = row.active && !hostedActive,
                enabled = !replyRunning,
                onClick = {
                    onDismiss()
                    phoneBrain.onUse(row.model.id)
                    onUsePhone()
                },
                onSettings = {
                    onDismiss()
                    onOpenModelSettings(row.model.id)
                },
            )
        }
        if (hostedConnected) {
            ModelOptionRow(
                name = settings.hostedModel,
                subtitle = "Hosted",
                active = hostedActive,
                enabled = !replyRunning,
                onClick = {
                    onDismiss()
                    onUseHosted()
                },
                onSettings = null,
            )
        }
        notice?.let { message ->
            Text(
                text = message,
                style = NovaType.labelSm,
                color = NovaColors.destructive,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
    }
}

@Composable
private fun ModelOptionRow(
    name: String,
    subtitle: String?,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onSettings: (() -> Unit)?,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .selectable(
                selected = active,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .alpha(if (enabled) 1f else 0.4f)
            .padding(start = 24.dp, end = if (onSettings != null) 8.dp else 24.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                if (active) {
                    Icon(
                        GlassIcons.Check,
                        contentDescription = null,
                        tint = NovaColors.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = NovaType.bodyLg,
                    color = NovaColors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                subtitle?.let { sub ->
                    Text(
                        text = sub,
                        style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                        color = NovaColors.onSurfaceVariant,
                    )
                }
            }
        }
        if (onSettings != null) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onSettings),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    GlassIcons.Settings,
                    contentDescription = "$name settings",
                    tint = NovaColors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}
