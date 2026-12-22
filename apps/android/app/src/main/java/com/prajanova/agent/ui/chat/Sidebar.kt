package com.prajanova.agent.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType

internal data class ChatEntry(
    val id: String,
    val title: String,
    val dateLabel: String,
)

private val SIDEBAR_DESTINATIONS = listOf(
    GlassIcons.Widgets to "Widgets",
    GlassIcons.Shelves to "Library",
    GlassIcons.SupportAgent to "Assistants",
    GlassIcons.Schedule to "Scheduled",
    GlassIcons.Tune to "Customise",
)

/**
 * Makes a full-screen overlay hit-testable so touches do not reach the sibling behind it.
 * Must not consume pointer changes, or child `clickable`s cancel taps with slight finger movement.
 */
internal fun Modifier.blockTouches(): Modifier = pointerInput(Unit) {}

/** Full-screen navigation sidebar: destinations, open chat list, notebooks, and bottom controls. */
@Composable
internal fun Sidebar(
    chats: List<ChatEntry>,
    onClose: () -> Unit,
    onOpenSearch: () -> Unit,
    onSelectChat: (String) -> Unit,
    onOpenLibrary: () -> Unit,
    onOpenAssistants: () -> Unit,
    onOpenScheduled: () -> Unit,
    onOpenCustomise: () -> Unit,
    onOpenNotebook: () -> Unit,
    onOpenSettings: () -> Unit,
    onNewChat: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(NovaColors.surface)
            .blockTouches()
            .systemBarsPadding(),
    ) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "NovaAgent",
                    style = NovaType.titleLg,
                    color = NovaColors.onSurface,
                    modifier = Modifier.weight(1f).semantics { heading() },
                )
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onOpenSearch),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GlassIcons.Search,
                        contentDescription = "Search chats",
                        tint = NovaColors.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button, onClick = onClose),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GlassIcons.Close,
                        contentDescription = "Close sidebar",
                        tint = NovaColors.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(top = 4.dp, bottom = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Column(Modifier.padding(horizontal = 24.dp)) {
                        for ((icon, label) in SIDEBAR_DESTINATIONS) {
                            when (label) {
                                "Library" -> SidebarActionRow(icon = icon, label = label, enabled = true, onClick = onOpenLibrary)
                                "Assistants" -> SidebarActionRow(icon = icon, label = label, enabled = true, onClick = onOpenAssistants)
                                "Scheduled" -> SidebarActionRow(icon = icon, label = label, enabled = true, onClick = onOpenScheduled)
                                "Customise" -> SidebarActionRow(icon = icon, label = label, enabled = true, onClick = onOpenCustomise)
                                else -> SidebarActionRow(icon = icon, label = label)
                            }
                        }
                    }

                    Column {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(start = 24.dp, end = 16.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "Chats",
                                style = NovaType.labelLg,
                                color = NovaColors.onSurfaceVariant,
                                modifier = Modifier.semantics { heading() },
                            )
                            Box(
                                Modifier
                                    .size(48.dp)
                                    .clip(CircleShape)
                                    .clickable(enabled = false, role = Role.Button, onClick = {}),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    GlassIcons.FilterList,
                                    contentDescription = "Filter chats",
                                    tint = NovaColors.onSurfaceVariant,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }

                        Column(Modifier.padding(horizontal = 24.dp)) {
                            if (chats.isEmpty()) {
                                Box(
                                    Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Text(
                                        "No chats yet",
                                        style = NovaType.bodyMd,
                                        color = NovaColors.onSurfaceVariant,
                                    )
                                }
                            } else {
                                for (chat in chats) {
                                    key(chat.id) {
                                        Box(
                                            Modifier
                                                .fillMaxWidth()
                                                .defaultMinSize(minHeight = 48.dp)
                                                .clip(RoundedCornerShape(28.dp))
                                                .clickable(role = Role.Button, onClick = { onSelectChat(chat.id) }),
                                            contentAlignment = Alignment.CenterStart,
                                        ) {
                                            Text(
                                                chat.title,
                                                style = NovaType.bodyMd,
                                                color = NovaColors.onSurface,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Column(Modifier.padding(horizontal = 24.dp)) {
                        Text(
                            "Notebooks",
                            style = NovaType.labelLg,
                            color = NovaColors.onSurfaceVariant,
                            modifier = Modifier
                                .padding(bottom = 4.dp)
                                .semantics { heading() },
                        )
                        SidebarActionRow(
                            icon = GlassIcons.Plus,
                            label = "New notebook",
                            enabled = true,
                            onClick = onOpenNotebook,
                        )
                    }
                }

                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(40.dp)
                        .background(
                            Brush.verticalGradient(
                                0f to Color.Transparent,
                                1f to NovaColors.surface,
                            ),
                        ),
                )
            }

            Row(
                Modifier
                    .fillMaxWidth()
                    .background(NovaColors.surface)
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(NovaColors.surfaceContainer)
                        .clickable(role = Role.Button, onClick = onOpenSettings),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        GlassIcons.Settings,
                        contentDescription = "Settings",
                        tint = NovaColors.onSurface,
                        modifier = Modifier.size(18.dp),
                    )
                }

                Row(
                    Modifier
                        .defaultMinSize(minHeight = 48.dp)
                        .clip(CircleShape)
                        .background(NovaColors.primary)
                        .clickable(role = Role.Button, onClick = onNewChat)
                        .padding(horizontal = 24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(
                        GlassIcons.EditSquare,
                        contentDescription = null,
                        tint = NovaColors.onPrimary,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(
                        "New chat",
                        style = NovaType.labelLg,
                        color = NovaColors.onPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun SidebarActionRow(
    icon: ImageVector,
    label: String,
    enabled: Boolean = false,
    onClick: () -> Unit = {},
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(28.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = NovaColors.onSurface,
            modifier = Modifier.size(18.dp),
        )
        Text(
            label,
            style = NovaType.bodyLg,
            color = NovaColors.onSurface,
        )
    }
}
