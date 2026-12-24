package com.prajanova.agent.ui.settings

import android.util.Log
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.vector.ImageVector
import com.prajanova.agent.host.phone.ScheduleTask
import java.time.LocalDateTime
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import com.prajanova.agent.host.phone.ContactResolver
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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

    var form by remember(taskId) { mutableStateOf<RuleForm?>(null) }
    var picking by rememberSaveable(taskId) { mutableStateOf(Picking.None) }
    var editContact by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(task) {
        if (task != null && form == null) form = RuleForm.from(task)
    }
    val f = form
    if (task == null || f == null) return
    fun set(next: RuleForm) {
        form = next
        problem = null
    }

    val hasChanges = f != RuleForm.from(task)
    val selectedDays = ScheduledTask.parseDays(f.days)

    ModelsScaffold {
        Column(
            Modifier
                .fillMaxSize()
                .imePadding(),
        ) {
            ModelsHeader(
                title = "Rule",
                onBack = ::exitOnce,
                backEnabled = !busy,
            )

            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                RuleCard {
                    Text(text = task.describe, style = NovaType.bodyLg, color = NovaColors.onSurface)
                    RuleText.lastRun(task, LocalDateTime.now())?.let {
                        Text(text = it, style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"), color = NovaColors.onSurfaceVariant)
                    }
                }

                RuleSection("Starts") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        RuleChip("At a time", selected = f.isTimed, modifier = Modifier.weight(1f)) { set(f.withTrigger("time")) }
                        RuleChip("When someone messages", selected = !f.isTimed, modifier = Modifier.weight(1f)) { set(f.withTrigger("message")) }
                    }
                    if (f.isTimed) {
                        RuleRow(f.time, icon = GlassIcons.Schedule) { picking = Picking.Time }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            for (day in DayOfWeek.entries) {
                                val selected = day in selectedDays
                                DayToggleCircle(
                                    day = day,
                                    selected = selected,
                                    enabled = !busy,
                                    onToggle = {
                                        val next = if (selected) selectedDays - day else selectedDays + day
                                        set(f.copy(days = ScheduledTask.formatDays(next)))
                                    },
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    if (f.needsContact) {
                        RuleRow(if (f.contact.isEmpty()) "Contact · choose" else "Contact · ${f.contact}") { editContact = "" }
                        RuleRow("App · WhatsApp", chevron = false) {}
                    }
                }

                if (!f.isTimed) {
                    RuleSection("Only between") {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.weight(1f)) {
                                RuleRow(if (f.windowFrom.isEmpty()) "Choose hours" else "${f.windowFrom} – ${f.windowTo}") { picking = Picking.From }
                            }
                            RuleChip("Any time", selected = f.windowFrom.isEmpty()) { set(f.copy(windowFrom = "", windowTo = "")) }
                        }
                    }
                }

                RuleSection("Does") {
                    RuleRadio("Send the same words", selected = f.action == "send_text") { set(f.copy(action = "send_text")) }
                    if (f.action == "send_text") {
                        NovaFormField(label = "What to send", value = f.text, onValueChange = { set(f.copy(text = it)) }, singleLine = false, minLines = 2, containerColor = NovaColors.surfaceContainerHigh)
                    }
                    if (!f.isTimed) {
                        RuleRadio("Write a reply", selected = f.action == "write_reply") { set(f.copy(action = "write_reply")) }
                        if (f.action == "write_reply") {
                            NovaFormField(label = "What the reply should say", value = f.note, onValueChange = { set(f.copy(note = it)) }, singleLine = false, minLines = 2, containerColor = NovaColors.surfaceContainerHigh)
                        }
                    }
                    RuleRadio("Do a task", selected = f.action == "agent") { set(f.copy(action = "agent")) }
                    if (f.action == "agent") {
                        NovaFormField(
                            label = "Request",
                            value = f.request,
                            onValueChange = { set(f.copy(request = it)) },
                            singleLine = false,
                            minLines = 2,
                            containerColor = NovaColors.surfaceContainerHigh,
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                        )
                    }
                }

                if (f.sends) RuleSection("How") {
                    RuleRadio(
                        "Do it by itself",
                        helper = "Sends without asking. You get a quiet 'Sent' notification.",
                        selected = f.mode != "ask_me",
                    ) { set(f.copy(mode = "auto")) }
                    RuleRadio(
                        "Ask me first",
                        helper = "Shows a notification with a Send button.",
                        selected = f.mode == "ask_me",
                    ) { set(f.copy(mode = "ask_me")) }
                }

            }

            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                problem?.let { Text(text = it, style = NovaType.bodyMd, color = NovaColors.destructive) }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.Top) {
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        NovaPillButton(
                            text = "Run now",
                            onClick = {
                                gate {
                                    tasks.runNow(task.id)
                                    Toast.makeText(context, "Running. You'll get a notification.", Toast.LENGTH_SHORT).show()
                                }
                            },
                            style = NovaButtonStyle.Outlined,
                            enabled = !hasChanges && !busy && task.isTimed,
                            horizontalPadding = 16.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (!task.isTimed) {
                            Text(text = "Runs when ${task.contact} messages", style = NovaType.labelSm, color = NovaColors.onSurfaceVariant)
                        }
                    }
                    NovaPillButton(
                        text = "Save",
                        onClick = {
                            when (val checked = ScheduleTask.check(f.toArgs())) {
                                is ScheduleTask.Ask -> problem = checked.question
                                is ScheduleTask.Checked -> {
                                    busy = true
                                    scope.launch {
                                        try {
                                            tasks.update(
                                                checked.task.copy(
                                                    id = task.id,
                                                    enabled = task.enabled,
                                                    lastRunMs = task.lastRunMs,
                                                    lastResult = task.lastResult,
                                                ),
                                            )
                                            exitOnce()
                                        } catch (e: CancellationException) {
                                            throw e
                                        } catch (e: Exception) {
                                            Log.w("NovaTask", "Saving the rule failed", e)
                                            problem = "Couldn't save the rule. Try again."
                                        } finally {
                                            busy = false
                                        }
                                    }
                                }
                            }
                        },
                        style = NovaButtonStyle.Primary,
                        enabled = hasChanges && !busy,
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

    when (picking) {
        Picking.None -> {}
        Picking.Time, Picking.From, Picking.To -> {
            val current = when (picking) {
                Picking.Time -> f.time
                Picking.From -> f.windowFrom.ifEmpty { "22:00" }
                else -> f.windowTo.ifEmpty { "08:00" }
            }
            val parsed = runCatching { LocalTime.parse(current) }.getOrDefault(LocalTime.of(7, 0))
            TimePickerDialog(
                initialHour = parsed.hour,
                initialMinute = parsed.minute,
                onDismiss = { picking = Picking.None },
                onConfirm = { h, m ->
                    val hhmm = String.format(Locale.US, "%02d:%02d", h, m)
                    picking = when (picking) {
                        Picking.Time -> { set(f.copy(time = hhmm)); Picking.None }
                        Picking.From -> { set(f.copy(windowFrom = hhmm, windowTo = f.windowTo.ifEmpty { "08:00" })); Picking.To }
                        else -> { set(f.copy(windowTo = hhmm)); Picking.None }
                    }
                },
            )
        }
    }

    editContact?.let { draft ->
        ContactPickerDialog(
            query = draft,
            onQueryChange = { editContact = it },
            onPick = { name ->
                set(f.copy(contact = name))
                editContact = null
            },
            onDismiss = { editContact = null },
        )
    }

    if (confirmDelete) {
        NovaDialog(
            title = "Delete this rule?",
            message = task.describe,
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
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w("NovaTask", "Deleting the rule failed", e)
                        problem = "Couldn't delete the rule. Try again."
                    } finally {
                        busy = false
                    }
                }
            },
            destructiveConfirm = true,
        )
    }
}

private enum class Picking { None, Time, From, To }

internal data class ContactPicks(
    val useTyped: String?,
    val matches: List<String>,
)

internal fun filterContacts(names: List<String>, query: String): ContactPicks {
    val q = query.trim()
    val matches = if (q.isEmpty()) {
        names
    } else {
        names.filter { it.contains(q, ignoreCase = true) }
    }
    val useTyped = q.takeIf { it.isNotEmpty() && names.none { n -> n.equals(it, ignoreCase = true) } }
    return ContactPicks(useTyped = useTyped, matches = matches)
}

@Composable
private fun ContactPickerDialog(
    query: String,
    onQueryChange: (String) -> Unit,
    onPick: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resolver = remember(context) { ContactResolver(context) }
    var contacts by remember { mutableStateOf<List<String>?>(null) }

    LaunchedEffect(resolver) {
        contacts = withContext(Dispatchers.IO) { resolver.allNames() }
    }

    NovaDialog(
        title = "Contact",
        onDismiss = onDismiss,
        dismissText = "Cancel",
    ) {
        NovaFormField(
            label = "Search contacts",
            value = query,
            onValueChange = onQueryChange,
            containerColor = NovaColors.surfaceContainerHigh,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        )
        val loaded = contacts
        if (loaded == null) {
            Text(
                text = "Loading contacts…",
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
            )
        } else {
            val picks = remember(loaded, query) { filterContacts(loaded, query) }
            if (loaded.isEmpty()) {
                Text(
                    text = "No contacts to show. Type the name as it shows in WhatsApp.",
                    style = NovaType.bodyMd,
                    color = NovaColors.onSurfaceVariant,
                )
            }
            if (picks.useTyped != null || picks.matches.isNotEmpty()) {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    picks.useTyped?.let { typed ->
                        item(key = "__use_typed__") {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .defaultMinSize(minHeight = 48.dp)
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(NovaColors.surfaceContainerHigh)
                                    .clickable(role = Role.Button) { onPick(typed) }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = "Use \"$typed\"",
                                    style = NovaType.bodyMd,
                                    color = NovaColors.accent,
                                )
                            }
                        }
                    }
                    items(picks.matches, key = { it }) { name ->
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .clickable(role = Role.Button) { onPick(name) }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                text = name,
                                style = NovaType.bodyMd,
                                color = NovaColors.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RuleCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer)
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

@Composable
private fun RuleSection(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingsSectionLabel(title)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(CardCornerShape)
                .background(NovaColors.surfaceContainer)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            content = content,
        )
    }
}

@Composable
private fun RuleChip(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(if (selected) NovaColors.onSurface else NovaColors.surfaceContainerHigh)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, style = NovaType.labelSm, color = if (selected) NovaColors.surface else NovaColors.onSurfaceVariant)
    }
}

@Composable
private fun RuleRow(text: String, icon: ImageVector? = null, chevron: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(NovaColors.surfaceContainerHigh)
            .clickable(enabled = chevron, role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (icon != null) Icon(icon, contentDescription = null, tint = NovaColors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Text(text = text, style = NovaType.bodyMd.copy(fontFeatureSettings = "tnum"), color = NovaColors.onSurface)
        }
        if (chevron) Icon(GlassIcons.ChevronRight, contentDescription = null, tint = NovaColors.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun RuleRadio(text: String, selected: Boolean, helper: String? = null, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(NovaColors.surfaceContainerHigh)
            .clickable(role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = if (helper == null) Alignment.CenterVertically else Alignment.Top,
    ) {
        Icon(
            if (selected) GlassIcons.RadioButtonChecked else GlassIcons.RadioButtonUnchecked,
            contentDescription = null,
            tint = if (selected) NovaColors.onSurface else NovaColors.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text = text, style = NovaType.bodyMd, color = NovaColors.onSurface)
            if (helper != null) Text(text = helper, style = NovaType.labelSm, color = NovaColors.onSurfaceVariant)
        }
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
