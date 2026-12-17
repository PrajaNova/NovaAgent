package dev.draco.launcher.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import dev.draco.launcher.skills.Skill
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.DracoSwitch
import dev.draco.launcher.ui.models.DracoTabChip
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType

internal enum class CustomiseTab { Discover, Connectors, Skills }

private data class ConnectorSpec(
    val id: String,
    val name: String,
    val description: String,
    val icon: ImageVector,
    val backedByPhoneControls: Boolean = false,
)

private val CONNECTORS = listOf(
    ConnectorSpec("calendar", "Calendar", "Check events and add reminders", GlassIcons.Calendar, backedByPhoneControls = true),
    ConnectorSpec("email", "Email", "Summarise threads and draft replies", GlassIcons.Mail),
    ConnectorSpec("files", "Files", "Search and reference your documents", GlassIcons.Folder, backedByPhoneControls = true),
    ConnectorSpec("music", "Music", "Play tracks and build playlists", GlassIcons.MusicNote),
    ConnectorSpec("smart_home", "Smart home", "Control lights, climate and routines", GlassIcons.Home),
)

@Composable
internal fun CustomiseScreen(
    selectedTab: CustomiseTab,
    onSelectTab: (CustomiseTab) -> Unit,
    skills: List<Skill>,
    onMenu: () -> Unit,
    onOpenPhoneControls: () -> Unit,
) {
    val status by rememberPhoneControlsStatus()

    ModelsScaffold {
        ModelsHeader(
            title = "Customise",
            onBack = onMenu,
            navigationIcon = GlassIcons.Menu,
            navigationDescription = "Open menu",
            trailing = {
                HeaderIconButton(
                    icon = GlassIcons.Search,
                    contentDescription = if (selectedTab == CustomiseTab.Skills) "Search skills" else "Search connectors",
                    enabled = false,
                    onClick = {},
                )
            },
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                DracoTabChip(label = "Discover", selected = false, enabled = false, onClick = {})
                DracoTabChip(
                    label = "Connectors",
                    selected = selectedTab == CustomiseTab.Connectors,
                    onClick = { onSelectTab(CustomiseTab.Connectors) },
                )
                DracoTabChip(
                    label = "Skills",
                    selected = selectedTab == CustomiseTab.Skills,
                    onClick = { onSelectTab(CustomiseTab.Skills) },
                )
            }

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                if (selectedTab == CustomiseTab.Skills) {
                    items(skills, key = { it.id }) { skill ->
                        SkillRow(skill)
                    }
                } else {
                    items(CONNECTORS, key = { it.id }) { connector ->
                        val connected = when (connector.id) {
                            "calendar" -> status.calendar
                            "files" -> status.files
                            else -> false
                        }
                        ConnectorRow(
                            connector = connector,
                            connected = connected,
                            onConnect = onOpenPhoneControls,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConnectorRow(
    connector: ConnectorSpec,
    connected: Boolean,
    onConnect: () -> Unit,
) {
    CustomiseRow(
        icon = connector.icon,
        title = connector.name,
        subtitle = connector.description,
    ) {
        if (connected) {
            Box(
                Modifier
                    .clip(CircleShape)
                    .background(DracoColors.surfaceContainer)
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Connected",
                    style = DracoType.labelLg,
                    color = DracoColors.onSurfaceVariant,
                )
            }
        } else {
            HeaderIconButton(
                icon = GlassIcons.Plus,
                contentDescription = "Connect ${connector.name}",
                enabled = connector.backedByPhoneControls,
                onClick = if (connector.backedByPhoneControls) onConnect else ({}),
            )
        }
    }
}

@Composable
private fun SkillRow(skill: Skill) {
    CustomiseRow(
        icon = skillIcon(skill.id),
        title = skill.name,
        subtitle = skill.description,
    ) {
        DracoSwitch(
            checked = true,
            onCheckedChange = {},
            contentDescription = "Toggle ${skill.name}",
            enabled = false,
        )
    }
}

@Composable
private fun CustomiseRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).padding(end = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(DracoColors.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    contentDescription = null,
                    tint = DracoColors.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = DracoType.bodyLg,
                    color = DracoColors.onSurface,
                )
                Text(
                    text = subtitle,
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                )
            }
        }
        trailing()
    }
}

private fun skillIcon(id: String): ImageVector = when (id) {
    "morning_briefing" -> GlassIcons.WbSunny
    "bedtime" -> GlassIcons.DarkMode
    "find_my_file" -> GlassIcons.Folder
    "research" -> GlassIcons.TravelExplore
    "documents" -> GlassIcons.Description
    "summarize_content" -> GlassIcons.NoteAdd
    "maps" -> GlassIcons.LocationOn
    "youtube" -> GlassIcons.PlayCircle
    "messaging" -> GlassIcons.ChatBubble
    "gmail" -> GlassIcons.Mail
    "whatsapp" -> GlassIcons.ChatBubble
    else -> GlassIcons.Widgets
}
