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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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

@Composable
internal fun SkillsScreen(
    skills: List<Skill>,
    onBack: () -> Unit,
) {
    ModelsScaffold {
        ModelsHeader(
            title = "Customise",
            onBack = onBack,
            navigationIcon = GlassIcons.Menu,
            navigationDescription = "Open menu",
            trailing = {
                HeaderIconButton(
                    icon = GlassIcons.Search,
                    contentDescription = "Search skills",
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
                DracoTabChip(label = "Connectors", selected = false, enabled = false, onClick = {})
                DracoTabChip(label = "Skills", selected = true, onClick = {})
            }

            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(16.dp),
                contentPadding = PaddingValues(bottom = 8.dp),
            ) {
                items(skills, key = { it.id }) { skill ->
                    SkillRow(skill)
                }
            }
        }
    }
}

@Composable
private fun SkillRow(skill: Skill) {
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
                    skillIcon(skill.id),
                    contentDescription = null,
                    tint = DracoColors.onSurface,
                    modifier = Modifier.size(20.dp),
                )
            }
            Column(Modifier.weight(1f)) {
                Text(
                    text = skill.name,
                    style = DracoType.bodyLg,
                    color = DracoColors.onSurface,
                )
                Text(
                    text = skill.description,
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                )
            }
        }
        DracoSwitch(
            checked = true,
            onCheckedChange = {},
            contentDescription = "Toggle ${skill.name}",
            enabled = false,
        )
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
