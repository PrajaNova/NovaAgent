package dev.nova.agent.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.nova.agent.schedule.ScheduledTask
import dev.nova.agent.schedule.TaskScheduler
import dev.nova.agent.ui.glass.GlassIcons
import dev.nova.agent.ui.models.AskNovaBarButton
import dev.nova.agent.ui.models.CardCornerShape
import dev.nova.agent.ui.models.NovaSwitch
import dev.nova.agent.ui.models.ModelsHeader
import dev.nova.agent.ui.models.ModelsScaffold
import dev.nova.agent.ui.theme.NovaColors
import dev.nova.agent.ui.theme.NovaType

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
    onMenu: () -> Unit,
    onTaskClick: (Long) -> Unit,
    onAskNova: () -> Unit,
) {
    val scheduled by remember(tasks) { tasks.tasks }.collectAsState(initial = null)

    ModelsScaffold {
        ModelsHeader(
            title = "Scheduled",
            onBack = onMenu,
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
                    text = "NovaAgent can do things for you at set times.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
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
                            style = NovaType.bodyMd,
                            color = NovaColors.onSurfaceVariant,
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
            AskNovaBarButton(text = "Ask NovaAgent", onClick = onAskNova)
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
            .background(NovaColors.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text(
                text = task.request,
                style = NovaType.bodyLg,
                color = NovaColors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = task.whenText,
                style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = NovaColors.onSurfaceVariant,
            )
        }
        NovaSwitch(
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
            .background(NovaColors.surfaceContainer)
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
                style = NovaType.bodyLg,
                color = NovaColors.onSurface,
            )
            Text(
                text = suggested.description,
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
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
