package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.formatModelSize

import com.prajanova.agent.core.ModelRowUi

import com.prajanova.agent.core.ModelRow

import com.prajanova.agent.core.PhoneBrainSettings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

/** Dropdown menu under the top bar title: ready on-phone models and shortcuts to Phone brain settings. */
@Composable
internal fun ModelPickerMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    phoneBrain: PhoneBrainSettings,
    replyRunning: Boolean,
    onOpenModels: () -> Unit,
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

        for (row in readyModels) {
            ModelOptionRow(
                row = row,
                enabled = !replyRunning,
                onClick = {
                    onDismiss()
                    phoneBrain.onUse(row.model.id)
                },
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
        if (readyModels.isNotEmpty()) {
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 4.dp),
                thickness = 1.dp,
                color = NovaColors.surfaceContainerHigh,
            )
        }
        ActionRow(
            icon = GlassIcons.Download,
            label = "Get more models",
            onClick = {
                onDismiss()
                onOpenModels()
            },
        )
        ActionRow(
            icon = GlassIcons.Tune,
            label = "Model settings",
            onClick = {
                onDismiss()
                onOpenModelSettings(rows.firstOrNull { it.active }?.model?.id ?: BuiltInModels.DEFAULT.id)
            },
        )
    }
}

@Composable
private fun ModelOptionRow(
    row: ModelRowUi,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    PickerRow(
        modifier = Modifier
            .selectable(
                selected = row.active,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .alpha(if (enabled) 1f else 0.4f),
        verticalPadding = 16.dp,
        leading = {
            if (row.active) {
                Icon(
                    GlassIcons.Check,
                    contentDescription = null,
                    tint = NovaColors.onSurface,
                    modifier = Modifier.size(18.dp),
                )
            }
        },
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = row.model.name,
                style = NovaType.bodyLg,
                color = NovaColors.onSurface,
            )
            row.model.sizeBytes?.let { size ->
                Text(
                    text = formatModelSize(size),
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ActionRow(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
) {
    PickerRow(
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick),
        verticalPadding = 8.dp,
        leading = {
            Icon(
                icon,
                contentDescription = null,
                tint = NovaColors.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        },
    ) {
        Text(
            text = label,
            style = NovaType.bodyLg,
            color = NovaColors.onSurface,
        )
    }
}

@Composable
private fun PickerRow(
    modifier: Modifier,
    verticalPadding: Dp,
    leading: @Composable () -> Unit,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .padding(horizontal = 24.dp, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
            leading()
        }
        content()
    }
}
