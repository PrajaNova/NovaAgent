package com.prajanova.agent.ui.chat

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

/** Dropdown menu under a reply card's redo button. */
@Composable
internal fun RedoMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ChatDropdownMenu(
        expanded = expanded,
        onDismiss = onDismiss,
        containerColor = NovaColors.surfaceContainerHigh,
        border = BorderStroke(1.dp, NovaColors.surfaceContainerHigh),
        modifier = modifier,
    ) {
        MenuRow(icon = GlassIcons.UnfoldMore, label = "Longer", enabled = false)
        MenuRow(icon = GlassIcons.UnfoldLess, label = "Shorter", enabled = false)
        MenuRow(icon = GlassIcons.Refresh, label = "Try again", enabled = false)
    }
}

/** Dropdown menu under the top bar's chat options button. */
@Composable
internal fun ChatMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    shareText: String?,
    onDelete: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    ChatDropdownMenu(
        expanded = expanded,
        onDismiss = onDismiss,
        containerColor = NovaColors.surfaceContainer,
        border = null,
        modifier = modifier,
    ) {
        MenuRow(
            icon = GlassIcons.Share,
            label = "Share",
            enabled = shareText != null,
            onClick = {
                onDismiss()
                shareText?.let(context::shareText)
            },
        )
        MenuRow(icon = GlassIcons.PushPin, label = "Pin", enabled = false)
        MenuRow(icon = GlassIcons.Edit, label = "Rename", enabled = false)
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 4.dp),
            thickness = 1.dp,
            color = NovaColors.surfaceContainerHigh,
        )
        MenuRow(
            icon = GlassIcons.Delete,
            label = "Delete",
            color = NovaColors.destructive,
            enabled = true,
            onClick = {
                onDismiss()
                onDelete()
            },
        )
    }
}

/** Formats [thread] as plain text for the Android share sheet, or null when nothing has text. */
internal fun formatThreadForShare(thread: List<ThreadItem>): String? = thread.mapNotNull { item ->
    when (item) {
        is ThreadItem.UserMsg -> item.text.takeIf { it.isNotBlank() }?.let { "You: $it" }
        is ThreadItem.AgentItem -> when (val c = item.card) {
            is AgentCard.Answer -> c.text.takeIf { it.isNotBlank() }?.let { "NovaAgent: $it" }
            is AgentCard.Done -> c.text.takeIf { it.isNotBlank() }?.let { "NovaAgent: $it" }
            is AgentCard.Stream -> c.text.takeIf { !c.running && it.isNotBlank() }?.let { "NovaAgent: $it" }
            else -> null
        }
    }
}.joinToString("\n\n").ifEmpty { null }

@Composable
private fun ChatDropdownMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    containerColor: Color,
    border: BorderStroke?,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    // Material 3 DropdownMenu adds 8dp vertical padding inside its menu column.
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        modifier = modifier.width(176.dp),
        offset = DpOffset(0.dp, 4.dp),
        shape = RoundedCornerShape(28.dp),
        containerColor = containerColor,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp,
        border = border,
        content = content,
    )
}

@Composable
private fun MenuRow(
    icon: ImageVector,
    label: String,
    color: Color = NovaColors.onSurface,
    enabled: Boolean = true,
    onClick: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = color,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = label,
            style = NovaType.bodyMd,
            color = color,
        )
    }
}
