package dev.draco.launcher.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import dev.draco.launcher.brain.llm.LlmOptions
import dev.draco.launcher.brain.models.TokenChange
import dev.draco.launcher.settings.LauncherSettings
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.home.ModelRow
import dev.draco.launcher.ui.home.ModelRowUi
import dev.draco.launcher.ui.home.PhoneBrainSettings
import dev.draco.launcher.ui.home.formatGb
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelSettingsScreen(
    modelId: String,
    settings: LauncherSettings,
    phoneBrain: PhoneBrainSettings,
    onBrainOptions: suspend (LlmOptions) -> Unit,
    onBack: () -> Unit,
) {
    val rows by phoneBrain.rows.collectAsState()
    val notice by phoneBrain.notice.collectAsState()
    val row = rows.firstOrNull { it.model.id == modelId }
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }

    LaunchedEffect(rows, modelId) {
        if (rows.isNotEmpty() && rows.none { it.model.id == modelId }) {
            onBack()
        }
    }

    if (row == null) return

    val o = settings.brain.fitting(row.model.maxContextTokens)
    val isReady = row.row == ModelRow.Ready
    val isInUse = isReady && row.active
    val differs = settings.brain != LlmOptions()
    val memoryValue = row.model.measuredPeakBytes?.let { "${formatGb(it)} GB" }
        ?: row.memoryNeedBytes?.let { "About ${formatGb(it)} GB" }

    ModelsScaffold {
        ModelsHeader(
            title = "Model settings",
            subtitle = row.model.name,
            onBack = onBack,
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 4.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(CardCornerShape)
                    .background(DracoColors.surfaceContainer),
            ) {
                if (memoryValue != null) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 16.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 16.dp)) {
                            Text("Memory used", style = DracoType.bodyMd, color = DracoColors.onSurface)
                            Text(
                                "RAM needed while this model is loaded.",
                                style = DracoType.labelSm,
                                color = DracoColors.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = memoryValue,
                            style = DracoType.labelLg.copy(fontFeatureSettings = "tnum"),
                            color = DracoColors.onSurface,
                        )
                    }
                    DracoDivider()
                }

                ContextLengthRow(
                    selected = o.contextTokens,
                    maxContextTokens = row.model.maxContextTokens,
                    onSelect = { tokens ->
                        scope.launch { onBrainOptions(settings.brain.copy(contextTokens = tokens)) }
                    },
                )
                DracoDivider()

                ProcessorRow(
                    cpu = o.cpu,
                    onSelectCpu = { cpu ->
                        if (cpu != o.cpu) {
                            scope.launch { onBrainOptions(settings.brain.copy(cpu = cpu)) }
                        }
                    },
                )
                DracoDivider()

                ThinkingRow(
                    contextTokens = o.contextTokens,
                    effectiveThinking = o.thinkingTokens,
                    savedThinking = settings.brain.thinkingTokens,
                    onChange = { tokens ->
                        scope.launch { onBrainOptions(settings.brain.copy(thinkingTokens = tokens)) }
                    },
                )
                DracoDivider()

                TemperatureRow(
                    temperature = o.temperature,
                    onSave = { value ->
                        scope.launch { onBrainOptions(settings.brain.copy(temperature = value)) }
                    },
                )
            }

            notice?.let { message ->
                Text(
                    text = message,
                    style = DracoType.bodySm,
                    color = DracoColors.destructive,
                )
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DracoPillButton(
                text = if (isInUse) "In use" else "Use this model",
                onClick = { phoneBrain.onUse(row.model.id) },
                style = DracoButtonStyle.Primary,
                enabled = isReady && !row.active,
                horizontalPadding = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            DracoPillButton(
                text = "Reset to defaults",
                onClick = { scope.launch { onBrainOptions(LlmOptions()) } },
                style = DracoButtonStyle.Outlined,
                enabled = differs,
                horizontalPadding = 24.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            if (isReady) {
                DracoPillButton(
                    text = "Delete download",
                    onClick = { confirmDelete = true },
                    style = DracoButtonStyle.Destructive,
                    horizontalPadding = 24.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (!row.model.builtIn) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    DracoPillButton(
                        text = "Edit",
                        onClick = { editing = true },
                        style = DracoButtonStyle.Outlined,
                        horizontalPadding = 16.dp,
                        modifier = Modifier.weight(1f),
                    )
                    DracoPillButton(
                        text = "Remove",
                        onClick = { phoneBrain.onRemove(row.model.id) },
                        style = DracoButtonStyle.Destructive,
                        horizontalPadding = 16.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

    if (editing) {
        EditModelDialog(
            row = row,
            phoneBrain = phoneBrain,
            onDone = { editing = false },
        )
    }

    if (confirmDelete) {
        DracoDialog(
            title = "Delete ${row.model.name}?",
            message = "You can download it again later.",
            onDismiss = { confirmDelete = false },
            dismissText = "Cancel",
            confirmText = "Delete",
            onConfirm = {
                confirmDelete = false
                phoneBrain.onDelete(row.model.id)
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun EditModelDialog(
    row: ModelRowUi,
    phoneBrain: PhoneBrainSettings,
    onDone: () -> Unit,
) {
    val model = row.model
    var name by remember(model.id) { mutableStateOf(model.name) }
    // Kept in memory only so a token is never written to saved state.
    var newToken by remember(model.id) { mutableStateOf("") }
    var showToken by remember(model.id) { mutableStateOf(false) }
    var clearToken by remember(model.id) { mutableStateOf(false) }

    DracoDialog(
        title = "Edit model",
        message = model.url,
        onDismiss = onDone,
        dismissText = "Cancel",
        confirmText = "Save",
        onConfirm = {
            val change = when {
                newToken.isNotBlank() -> TokenChange.Set(newToken.trim())
                clearToken -> TokenChange.Clear
                else -> TokenChange.Keep
            }
            phoneBrain.onEdit(model.id, name, change)
            onDone()
        },
    ) {
        DracoFormField(
            label = "Name",
            value = name,
            onValueChange = { name = it },
            containerColor = DracoColors.surfaceContainerHigh,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
        )
        if (row.hasToken && !clearToken) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Token saved",
                    style = DracoType.bodyMd,
                    color = DracoColors.onSurfaceVariant,
                )
                DracoPillButton(
                    text = "Clear",
                    onClick = { clearToken = true },
                    style = DracoButtonStyle.Tonal,
                )
            }
        }
        DracoFormField(
            label = if (row.hasToken) "New token (optional)" else "Hugging Face token (optional)",
            value = newToken,
            onValueChange = { newToken = it },
            containerColor = DracoColors.surfaceContainerHigh,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            // Never feed a token into keyboard suggestions or learned words.
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            trailing = {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { showToken = !showToken },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = if (showToken) GlassIcons.Visibility else GlassIcons.VisibilityOff,
                        contentDescription = if (showToken) "Hide token" else "Show token",
                        tint = DracoColors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
            },
        )
    }
}

@Composable
private fun ContextLengthRow(
    selected: Int,
    maxContextTokens: Int?,
    onSelect: (Int) -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val choices = remember(maxContextTokens) {
        LlmOptions.CONTEXT_CHOICES.filter { it <= (maxContextTokens ?: Int.MAX_VALUE) }
    }
    Box(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .clickable(role = Role.Button) { menuOpen = true }
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text("Context length", style = DracoType.bodyMd, color = DracoColors.onSurface)
                Text(
                    "How much of a chat the model remembers.",
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                )
            }
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = formatContextCount(selected),
                        style = DracoType.labelLg.copy(fontFeatureSettings = "tnum"),
                        color = DracoColors.onSurfaceVariant,
                    )
                    Icon(
                        GlassIcons.UnfoldMore,
                        contentDescription = null,
                        tint = DracoColors.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    offset = DpOffset(0.dp, 4.dp),
                    shape = RoundedCornerShape(28.dp),
                    containerColor = DracoColors.surfaceContainerHigh,
                    tonalElevation = 0.dp,
                    shadowElevation = 0.dp,
                    border = null,
                ) {
                    for (choice in choices) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .selectable(
                                    selected = choice == selected,
                                    role = Role.RadioButton,
                                    onClick = {
                                        menuOpen = false
                                        if (choice != selected) onSelect(choice)
                                    },
                                )
                                .padding(horizontal = 20.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
                                if (choice == selected) {
                                    Icon(
                                        GlassIcons.Check,
                                        contentDescription = null,
                                        tint = DracoColors.onSurface,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                            Text(
                                text = formatContextCount(choice),
                                style = DracoType.bodyLg.copy(fontFeatureSettings = "tnum"),
                                color = DracoColors.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ProcessorRow(
    cpu: Boolean,
    onSelectCpu: (Boolean) -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 16.dp)) {
            Text("Run on GPU or CPU", style = DracoType.bodyMd, color = DracoColors.onSurface)
            Text(
                "GPU is faster; CPU works on more phones.",
                style = DracoType.labelSm,
                color = DracoColors.onSurfaceVariant,
            )
        }
        var pillHeightPx by remember { mutableStateOf(0) }
        Row(
            Modifier
                .drawBehind {
                    if (pillHeightPx > 0) {
                        val trackHeight = pillHeightPx + 8.dp.toPx()
                        val radius = trackHeight / 2f
                        drawRoundRect(
                            color = DracoColors.surfaceContainerHigh,
                            topLeft = Offset(0f, (size.height - trackHeight) / 2f),
                            size = Size(size.width, trackHeight),
                            cornerRadius = CornerRadius(radius, radius),
                        )
                    }
                }
                .padding(horizontal = 4.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProcessorSegment(
                label = "GPU",
                selected = !cpu,
                onVisualHeight = { if (it > pillHeightPx) pillHeightPx = it },
                onClick = { onSelectCpu(false) },
            )
            ProcessorSegment(
                label = "CPU",
                selected = cpu,
                onVisualHeight = { if (it > pillHeightPx) pillHeightPx = it },
                onClick = { onSelectCpu(true) },
            )
        }
    }
}

@Composable
private fun ProcessorSegment(
    label: String,
    selected: Boolean,
    onVisualHeight: (Int) -> Unit,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .onSizeChanged { onVisualHeight(it.height) }
                .clip(CircleShape)
                .background(if (selected) DracoColors.onSurface else Color.Transparent)
                .padding(horizontal = 10.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = DracoType.labelSm,
                color = if (selected) DracoColors.surface else DracoColors.onSurfaceVariant,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ThinkingRow(
    contextTokens: Int,
    effectiveThinking: Int,
    savedThinking: Int,
    onChange: (Int) -> Unit,
) {
    val maxThinking = LlmOptions.maxThinking(contextTokens)
    val choices = LlmOptions.THINKING_CHOICES.filter { it > 0 && it <= maxThinking }
    val enabled = effectiveThinking > 0

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text("Thinking", style = DracoType.bodyMd, color = DracoColors.onSurface)
                Text(
                    "Lets the model reason before replying.",
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                )
            }
            DracoSwitch(
                checked = enabled,
                onCheckedChange = { on ->
                    val next = if (on) minOf(if (savedThinking > 0) savedThinking else 256, maxThinking) else 0
                    onChange(next)
                },
                contentDescription = "Thinking",
            )
        }

        if (enabled && choices.size > 1) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(0.dp),
            ) {
                for (tokens in choices) {
                    val selected = tokens == effectiveThinking
                    Box(
                        Modifier
                            .defaultMinSize(minHeight = 48.dp)
                            .selectable(
                                selected = selected,
                                role = Role.RadioButton,
                                onClick = { if (!selected) onChange(tokens) },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .clip(CircleShape)
                                .background(if (selected) DracoColors.onSurface else DracoColors.surfaceContainerHigh)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "$tokens tokens",
                                style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
                                color = if (selected) DracoColors.surface else DracoColors.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TemperatureRow(
    temperature: Double,
    onSave: (Double) -> Unit,
) {
    val max = LlmOptions.MAX_TEMPERATURE.toFloat()
    var draft by remember(temperature) { mutableStateOf(temperature.toFloat()) }

    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f).padding(end = 16.dp)) {
                Text("Temperature", style = DracoType.bodyMd, color = DracoColors.onSurface)
                Text(
                    "Lower is steadier; higher is more creative.",
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                )
            }
            Text(
                text = String.format(Locale.US, "%.1f", draft),
                style = DracoType.labelLg.copy(fontFeatureSettings = "tnum"),
                color = DracoColors.onSurface,
            )
        }
        DracoSlider(
            value = draft,
            onValueChange = { raw -> draft = ((raw * 10f).roundToInt() / 10f).coerceIn(0f, max) },
            onValueChangeFinished = { onSave(draft.toDouble()) },
            valueRange = 0f..max,
            steps = 14,
        )
    }
}

private fun formatContextCount(tokens: Int): String =
    NumberFormat.getIntegerInstance(Locale.US).format(tokens)
