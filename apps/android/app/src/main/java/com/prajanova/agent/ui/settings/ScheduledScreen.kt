package com.prajanova.agent.ui.settings

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.AskNovaBarButton
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.models.NovaDialog
import com.prajanova.agent.ui.models.NovaSwitch
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import kotlinx.coroutines.launch

private data class SuggestedTask(
    val title: String,
    val description: String,
    val request: String,
    val time: String,
    val days: String,
)

private val SUGGESTED_TASKS = listOf(
    SuggestedTask(
        title = "News digest",
        description = "Get a daily summary of the top news.",
        request = "Search the web for the top world news",
        time = "08:00",
        days = "daily",
    ),
    SuggestedTask(
        title = "Study quiz",
        description = "Test your knowledge with daily practice questions.",
        request = "Quiz me with three general knowledge questions, and put the answers at the end",
        time = "18:00",
        days = "daily",
    ),
    SuggestedTask(
        title = "Weekly meal plan",
        description = "Set up a weekly meal plan and shopping list.",
        request = "Plan dinners for the week and write a shopping list",
        time = "10:00",
        days = "sunday",
    ),
)

@Composable
internal fun ScheduledScreen(
    tasks: TaskScheduler,
    onMenu: () -> Unit,
    onTaskClick: (Long) -> Unit,
    onAskNova: () -> Unit,
) {
    val scheduled by remember(tasks) { tasks.tasks }.collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    val gate = rememberNotificationGate()
    var addingSuggestion by remember { mutableStateOf(false) }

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
                            onToggle = { enabled ->
                                if (enabled) {
                                    gate { scope.launch { tasks.setEnabled(task.id, true) } }
                                } else {
                                    scope.launch { tasks.setEnabled(task.id, false) }
                                }
                            },
                        )
                    }
                }
            }

            val existingRequests = loaded.orEmpty().map { it.request }.toSet()
            val visibleSuggestions = SUGGESTED_TASKS.filter { it.request !in existingRequests }
            if (visibleSuggestions.isNotEmpty()) {
                item(key = "suggested_header") {
                    SettingsSectionLabel(
                        title = "Suggested",
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                items(visibleSuggestions, key = { it.title }) { suggested ->
                    SuggestedTaskCard(
                        suggested = suggested,
                        enabled = !addingSuggestion,
                        onAdd = {
                            gate {
                                if (addingSuggestion) return@gate
                                addingSuggestion = true
                                scope.launch {
                                    try {
                                        val newId = tasks.add(
                                            ScheduledTask(
                                                request = suggested.request,
                                                time = suggested.time,
                                                days = suggested.days,
                                            ),
                                        )
                                        onTaskClick(newId)
                                    } finally {
                                        addingSuggestion = false
                                    }
                                }
                            }
                        },
                    )
                }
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
    onToggle: (Boolean) -> Unit,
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
                text = if (task.action == "agent") task.request else task.describe.substringAfter(" · "),
                style = NovaType.bodyLg,
                color = NovaColors.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = if (task.isTimed) task.whenText else task.describe.substringBefore(" · "),
                style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = NovaColors.onSurfaceVariant,
            )
            if (task.lastResult.isNotEmpty()) {
                Text(
                    text = "Last run: ${task.lastResult}",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
        }
        NovaSwitch(
            checked = task.enabled,
            onCheckedChange = onToggle,
            contentDescription = "Toggle ${task.request.ifEmpty { task.describe }}",
        )
    }
}

@Composable
private fun SuggestedTaskCard(
    suggested: SuggestedTask,
    enabled: Boolean,
    onAdd: () -> Unit,
) {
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
            enabled = enabled,
            onClick = onAdd,
        )
    }
}

@Composable
internal fun rememberNotificationGate(): (action: () -> Unit) -> Unit {
    val context = LocalContext.current
    var pendingAction by remember { mutableStateOf<(() -> Unit)?>(null) }
    var showDialog by remember { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val action = pendingAction
        pendingAction = null
        if (granted) action?.invoke() else showDialog = true
    }

    if (showDialog) {
        NovaDialog(
            title = "Turn on notifications",
            message = "Scheduled answers arrive as notifications.",
            onDismiss = { showDialog = false },
            dismissText = "Cancel",
            confirmText = "Open settings",
            onConfirm = {
                showDialog = false
                context.startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            },
        )
    }

    return remember(context, launcher) {
        { action ->
            val granted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) {
                action()
            } else {
                pendingAction = action
                launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
}
