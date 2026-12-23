package com.prajanova.agent.ui.settings

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.models.CardCornerShape
import com.prajanova.agent.ui.models.NovaButtonStyle
import com.prajanova.agent.ui.models.NovaDialog
import com.prajanova.agent.ui.models.NovaFormField
import com.prajanova.agent.ui.models.NovaPillButton
import com.prajanova.agent.ui.models.ModelsHeader
import com.prajanova.agent.ui.models.ModelsScaffold
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import java.time.DayOfWeek
import java.time.LocalTime
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.launch

@Composable
internal fun ScheduledTaskScreen(
    taskId: Long,
    tasks: TaskScheduler,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val gate = rememberNotificationGate()
    val allTasks by remember(tasks) { tasks.tasks }.collectAsState(initial = null)
    val task = allTasks?.firstOrNull { it.id == taskId }

    var exited by remember { mutableStateOf(false) }
    fun exitOnce() {
        if (!exited) {
            exited = true
            onBack()
        }
    }

    LaunchedEffect(allTasks, task) {
        if (allTasks != null && task == null) {
            exitOnce()
        }
    }

    var initialized by rememberSaveable(taskId) { mutableStateOf(false) }
    var request by rememberSaveable(taskId) { mutableStateOf("") }
    var hour by rememberSaveable(taskId) { mutableIntStateOf(7) }
    var minute by rememberSaveable(taskId) { mutableIntStateOf(0) }
    var daysMask by rememberSaveable(taskId) { mutableIntStateOf(0) }
    var showTimePicker by rememberSaveable(taskId) { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }

    LaunchedEffect(task) {
        if (task != null && !initialized) {
            val parsed = runCatching { LocalTime.parse(task.time) }.getOrDefault(LocalTime.of(7, 0))
            request = task.request
            hour = parsed.hour
            minute = parsed.minute
            daysMask = task.selectedDays().fold(0) { acc, day -> acc or (1 shl day.ordinal) }
            initialized = true
        }
    }

    if (task == null || !initialized) return

    val selectedDays = DayOfWeek.entries.filter { (daysMask and (1 shl it.ordinal)) != 0 }.toSet()
    val formattedTime = String.format(Locale.US, "%02d:%02d", hour, minute)
    val formattedDays = ScheduledTask.formatDays(selectedDays)
    val trimmedRequest = request.trim()
    // Until the Stitch Schedule screen exists, only a timed rule's time and an agent rule's request can be edited here.
    val editsRequest = task.action == "agent"
    val editsTime = task.isTimed
    val hasChanges = (editsRequest && trimmedRequest != task.request.trim()) ||
        (editsTime && formattedTime != task.time) ||
        (editsTime && formattedDays != ScheduledTask.formatDays(task.selectedDays()))
    val canSave = (!editsRequest || trimmedRequest.isNotBlank()) && (!editsTime || selectedDays.isNotEmpty()) && hasChanges && !busy

    ModelsScaffold {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            ModelsHeader(title = "Scheduled task", onBack = ::exitOnce, backEnabled = !busy)

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(24.dp),
            ) {
                Text(text = task.describe, style = NovaType.bodyLg, color = NovaColors.onSurface)
                if (task.lastResult.isNotEmpty()) {
                    Text(text = "Last run: ${task.lastResult}", style = NovaType.labelSm, color = NovaColors.onSurfaceVariant)
                }

                if (editsRequest) NovaFormField(
                    label = "Request",
                    value = request,
                    onValueChange = { request = it },
                    singleLine = false,
                    minLines = 3,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                )

                if (editsTime) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSectionLabel("Time")
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .clip(CardCornerShape)
                            .background(NovaColors.surfaceContainer)
                            .clickable(enabled = !busy, role = Role.Button) { showTimePicker = true }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                GlassIcons.Schedule,
                                contentDescription = null,
                                tint = NovaColors.onSurfaceVariant,
                                modifier = Modifier.size(18.dp),
                            )
                            Text(
                                text = formattedTime,
                                style = NovaType.bodyLg.copy(fontFeatureSettings = "tnum"),
                                color = NovaColors.onSurface,
                            )
                        }
                        Icon(
                            GlassIcons.ChevronRight,
                            contentDescription = null,
                            tint = NovaColors.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (editsTime) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    SettingsSectionLabel("Repeat")
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        for (day in DayOfWeek.entries) {
                            val bit = 1 shl day.ordinal
                            val selected = (daysMask and bit) != 0
                            DayToggleCircle(
                                day = day,
                                selected = selected,
                                enabled = !busy,
                                onToggle = {
                                    daysMask = if (selected) daysMask and bit.inv() else daysMask or bit
                                },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NovaPillButton(
                        text = "Run now",
                        onClick = {
                            gate {
                                tasks.runNow(task.id)
                                Toast.makeText(
                                    context,
                                    "Running. The answer will be a notification.",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                        },
                        style = NovaButtonStyle.Outlined,
                        enabled = !hasChanges && !busy && task.isTimed,
                        horizontalPadding = 16.dp,
                        modifier = Modifier.weight(1f),
                    )
                    NovaPillButton(
                        text = "Save",
                        onClick = {
                            if (!canSave) return@NovaPillButton
                            busy = true
                            scope.launch {
                                try {
                                    tasks.update(
                                        task.copy(
                                            request = trimmedRequest,
                                            time = formattedTime,
                                            days = formattedDays,
                                        ),
                                    )
                                    exitOnce()
                                } finally {
                                    busy = false
                                }
                            }
                        },
                        style = NovaButtonStyle.Primary,
                        enabled = canSave,
                        horizontalPadding = 16.dp,
                        modifier = Modifier.weight(1f),
                    )
                }

                NovaPillButton(
                    text = "Delete",
                    onClick = { confirmDelete = true },
                    style = NovaButtonStyle.Destructive,
                    enabled = !busy,
                    horizontalPadding = 24.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }

    if (showTimePicker) {
        TimePickerDialog(
            initialHour = hour,
            initialMinute = minute,
            onDismiss = { showTimePicker = false },
            onConfirm = { pickedHour, pickedMinute ->
                hour = pickedHour
                minute = pickedMinute
                showTimePicker = false
            },
        )
    }

    if (confirmDelete) {
        NovaDialog(
            title = "Delete scheduled task?",
            message = task.request.ifEmpty { task.describe },
            onDismiss = { confirmDelete = false },
            dismissText = "Cancel",
            confirmText = "Delete",
            onConfirm = {
                confirmDelete = false
                busy = true
                scope.launch {
                    try {
                        tasks.delete(task.id)
                        exitOnce()
                    } finally {
                        busy = false
                    }
                }
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun DayToggleCircle(
    day: DayOfWeek,
    selected: Boolean,
    enabled: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val shortLabel = day.shortLetter()
    val fullName = day.getDisplayName(TextStyle.FULL, Locale.ENGLISH)
    Box(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .toggleable(
                value = selected,
                enabled = enabled,
                role = Role.Checkbox,
                onValueChange = { onToggle() },
            )
            .semantics { contentDescription = fullName },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (selected) NovaColors.onSurface else NovaColors.surfaceContainer),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = shortLabel,
                style = NovaType.labelLg,
                color = if (selected) NovaColors.surface else NovaColors.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimePickerDialog(
    initialHour: Int,
    initialMinute: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int, Int) -> Unit,
) {
    val pickerState = rememberTimePickerState(
        initialHour = initialHour,
        initialMinute = initialMinute,
        is24Hour = true,
    )
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(CardCornerShape)
                    .background(NovaColors.surfaceContainer)
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    text = "Select time",
                    style = NovaType.titleLg,
                    color = NovaColors.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { heading() },
                )
                TimePicker(
                    state = pickerState,
                    colors = TimePickerDefaults.colors(
                        clockDialColor = NovaColors.surfaceContainerHigh,
                        selectorColor = NovaColors.primary,
                        containerColor = NovaColors.surfaceContainer,
                        periodSelectorBorderColor = NovaColors.outline,
                        clockDialSelectedContentColor = NovaColors.onPrimary,
                        clockDialUnselectedContentColor = NovaColors.onSurface,
                        timeSelectorSelectedContainerColor = NovaColors.primary,
                        timeSelectorUnselectedContainerColor = NovaColors.surfaceContainerHigh,
                        timeSelectorSelectedContentColor = NovaColors.onPrimary,
                        timeSelectorUnselectedContentColor = NovaColors.onSurface,
                    ),
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    NovaPillButton(
                        text = "Cancel",
                        onClick = onDismiss,
                        style = NovaButtonStyle.Outlined,
                        horizontalPadding = 8.dp,
                        modifier = Modifier.weight(1f),
                    )
                    NovaPillButton(
                        text = "OK",
                        onClick = { onConfirm(pickerState.hour, pickerState.minute) },
                        style = NovaButtonStyle.Primary,
                        horizontalPadding = 8.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

private fun DayOfWeek.shortLetter(): String = when (this) {
    DayOfWeek.MONDAY -> "M"
    DayOfWeek.TUESDAY -> "T"
    DayOfWeek.WEDNESDAY -> "W"
    DayOfWeek.THURSDAY -> "T"
    DayOfWeek.FRIDAY -> "F"
    DayOfWeek.SATURDAY -> "S"
    DayOfWeek.SUNDAY -> "S"
}
