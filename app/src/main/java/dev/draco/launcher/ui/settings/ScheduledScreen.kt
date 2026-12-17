package dev.draco.launcher.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.draco.launcher.schedule.ScheduledTask
import dev.draco.launcher.schedule.TaskScheduler
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.models.CardCornerShape
import dev.draco.launcher.ui.models.DracoSwitch
import dev.draco.launcher.ui.models.ModelsHeader
import dev.draco.launcher.ui.models.ModelsScaffold
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType

private data class SuggestedTask(
    val title: String,
    val description: String,
)

private val SUGGESTED_TASKS = listOf(
    SuggestedTask("News digest", "Get a daily summary on topics you follow."),
    SuggestedTask("Study quiz", "Test your knowledge with daily practice questions."),
    SuggestedTask("Weekly meal plan", "Set up a weekly meal plan and shopping list."),
)

@Composable
internal fun ScheduledScreen(
    tasks: TaskScheduler,
    onBack: () -> Unit,
    onTaskClick: (Long) -> Unit,
    onAskDraco: () -> Unit,
) {
    val scheduled by remember(tasks) { tasks.tasks }.collectAsState(initial = null)

    ModelsScaffold {
        ModelsHeader(
            title = "Scheduled",
            onBack = onBack,
            navigationIcon = GlassIcons.Menu,
            navigationDescription = "Open menu",
            trailing = {
                HeaderIconButton(
                    icon = GlassIcons.FilterList,
                    contentDescription = "Filter scheduled tasks",
                    enabled = false,
                    onClick = {},
                )
            },
        )

        LazyColumn(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
        ) {
            item(key = "intro") {
                Text(
                    text = "Draco can do things for you at set times.",
                    style = DracoType.bodyMd,
                    color = DracoColors.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            }

            item(key = "active_header") {
                SettingsSectionLabel("Active")
            }

            val loaded = scheduled
            if (loaded != null) {
                if (loaded.isEmpty()) {
                    item(key = "active_empty") {
                        Text(
                            text = "Nothing yet. Try \"Every morning at 7 give me my briefing\" in the chat.",
                            style = DracoType.bodyMd,
                            color = DracoColors.onSurfaceVariant,
                            modifier = Modifier.padding(bottom = 8.dp),
                        )
                    }
                } else {
                    items(loaded, key = { it.id }) { task ->
                        ScheduledTaskRow(
                            task = task,
                            onClick = { onTaskClick(task.id) },
                        )
                    }
                }
            }

            item(key = "suggested_header") {
                SettingsSectionLabel(
                    title = "Suggested",
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            items(SUGGESTED_TASKS, key = { it.title }) { suggested ->
                SuggestedTaskCard(suggested)
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
        ) {
            AskDracoBarButton(onClick = onAskDraco)
        }
    }
}

@Composable
private fun ScheduledTaskRow(
    task: ScheduledTask,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CardCornerShape)
            .background(DracoColors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = task.request,
                style = DracoType.bodyLg,
                color = DracoColors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = task.whenText,
                style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = DracoColors.onSurfaceVariant,
            )
        }
        DracoSwitch(
            checked = true,
            onCheckedChange = {},
            contentDescription = "Toggle ${task.request}",
            enabled = false,
        )
    }
}

@Composable
private fun SuggestedTaskCard(suggested: SuggestedTask) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CardCornerShape)
            .background(DracoColors.surfaceContainer)
            .padding(start = 24.dp, end = 8.dp, top = 16.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            Modifier.weight(1f).padding(end = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = suggested.title,
                style = DracoType.bodyLg,
                color = DracoColors.onSurface,
            )
            Text(
                text = suggested.description,
                style = DracoType.bodyMd,
                color = DracoColors.onSurfaceVariant,
            )
        }
        HeaderIconButton(
            icon = GlassIcons.Plus,
            contentDescription = "Add ${suggested.title}",
            enabled = false,
            onClick = {},
        )
    }
}

@Composable
private fun AskDracoBarButton(onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 80.dp)
            .clip(CircleShape)
            .background(DracoColors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = "Ask Draco" }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                GlassIcons.Plus,
                contentDescription = null,
                tint = DracoColors.onSurface,
                modifier = Modifier.size(26.dp),
            )
        }
        Text(
            text = "Ask Draco",
            style = DracoType.bodyLg,
            color = DracoColors.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                GlassIcons.Mic,
                contentDescription = null,
                tint = DracoColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(DracoColors.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Waveform,
                contentDescription = null,
                tint = DracoColors.onPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}
