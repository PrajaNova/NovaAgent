package com.prajanova.agent.ui.models

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.prajanova.agent.core.LlmOptions
import com.prajanova.agent.core.MemoryGate
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.core.parseTokenInput
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import java.text.NumberFormat
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

@Composable
internal fun ModelSettingsScreen(
    modelId: String,
    brainOptions: Flow<LlmOptions>,
    phoneBrain: PhoneBrainSettings,
    memoryGate: MemoryGate,
    onSave: suspend (LlmOptions) -> Unit,
    onBack: () -> Unit,
) {
    val rows by phoneBrain.rows.collectAsState()
    val notice by phoneBrain.notice.collectAsState()
    val saved by brainOptions.collectAsState(initial = null)
    val row = rows.firstOrNull { it.model.id == modelId }
    val scope = rememberCoroutineScope()
    var confirmDelete by remember { mutableStateOf(false) }
    var confirmDiscard by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var draft by remember(modelId) { mutableStateOf<LlmOptions?>(null) }
    var contextText by remember(modelId) { mutableStateOf<String?>(null) }
    var thinkingEnabled by remember(modelId) { mutableStateOf<Boolean?>(null) }
    var thinkingText by remember(modelId) { mutableStateOf<String?>(null) }

    LaunchedEffect(saved, row?.model?.maxContextTokens) {
        val raw = saved ?: return@LaunchedEffect
        val model = row?.model ?: return@LaunchedEffect
        val current = raw.fitting(model.maxContextTokens)
        if (draft == null) {
            draft = current
            contextText = formatTokenCount(current.contextTokens)
            thinkingEnabled = current.thinkingTokens > 0
            thinkingText = if (current.thinkingTokens > 0) formatTokenCount(current.thinkingTokens) else ""
        }
    }

    LaunchedEffect(rows, modelId) {
        if (rows.isNotEmpty() && rows.none { it.model.id == modelId }) {
            onBack()
        }
    }

    if (row == null) return
    val currentSaved = saved?.fitting(row.model.maxContextTokens) ?: return
    val currentDraft = draft ?: currentSaved
    val maxContext = LlmOptions.maxContext(row.model.maxContextTokens)
    val currentContextText = contextText ?: formatTokenCount(currentDraft.contextTokens)
    val parsedContext = parseTokenInput(currentContextText)
    val contextValid = parsedContext != null && parsedContext in LlmOptions.MIN_CONTEXT_TOKENS..maxContext
    val effectiveContext = if (contextValid) parsedContext!! else currentDraft.contextTokens

    val isThinkingOn = thinkingEnabled ?: (currentDraft.thinkingTokens > 0)
    val maxThinking = LlmOptions.maxThinking(effectiveContext)
    val currentThinkingText = thinkingText
        ?: if (currentDraft.thinkingTokens > 0) formatTokenCount(currentDraft.thinkingTokens) else ""
    val parsedThinking = if (isThinkingOn) parseTokenInput(currentThinkingText) else 0
    val thinkingValid = !isThinkingOn || (parsedThinking != null && parsedThinking in 1..maxThinking)

    val isFormValid = contextValid && thinkingValid
    val hasChanges = currentDraft != currentSaved
    val dirty = hasChanges || !isFormValid
    val handleBack = { if (dirty) confirmDiscard = true else onBack() }

    BackHandler(enabled = dirty) { confirmDiscard = true }

    val isReady = row.row == ModelRow.Ready
    val defaults = LlmOptions().fitting(row.model.maxContextTokens)
    val canReset = currentDraft != defaults ||
        currentContextText != formatTokenCount(defaults.contextTokens) ||
        isThinkingOn

    val memoryFits = remember(parsedContext, contextValid, row.model, currentSaved.contextTokens) {
        if (!contextValid || parsedContext == null) {
            true
        } else {
            val adjusted = row.model.measuredPeakBytes?.let { peak ->
                val moved = peak + (parsedContext - currentSaved.contextTokens) * LlmOptions.BYTES_PER_CONTEXT_TOKEN
                row.model.copy(measuredPeakBytes = moved.takeIf { it > 0L })
            } ?: row.model
            memoryGate.fits(adjusted, parsedContext)
        }
    }

    ModelsScaffold {
        ModelsHeader(
            title = "Model settings",
            subtitle = row.model.name,
            onBack = handleBack,
            trailing = if (isReady) {
                {
                    Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button) { confirmDelete = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Delete,
                            contentDescription = "Delete model",
                            tint = NovaColors.destructive,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            } else {
                null
            },
        )

        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SettingsCard(contentDescription = "Context and reasoning") {
                ContextLengthRow(
                    text = currentContextText,
                    error = if (!contextValid) {
                        "Use ${formatTokenCount(LlmOptions.MIN_CONTEXT_TOKENS)} to ${formatTokenCount(maxContext)}"
                    } else {
                        null
                    },
                    warning = if (contextValid && !memoryFits) "May not fit in this phone's memory" else null,
                    onTextChange = { next ->
                        contextText = next
                        val parsed = parseTokenInput(next)
                        if (parsed != null && parsed in LlmOptions.MIN_CONTEXT_TOKENS..maxContext) {
                            draft = currentDraft.copy(contextTokens = parsed)
                        }
                    },
                )
                NovaDivider()

                ThinkingRow(
                    enabled = isThinkingOn,
                    text = currentThinkingText,
                    error = if (isThinkingOn && !thinkingValid) {
                        "Use 1 to ${formatTokenCount(maxThinking)}"
                    } else {
                        null
                    },
                    onToggle = { on ->
                        thinkingEnabled = on
                        if (on) {
                            val next = minOf(LlmOptions.DEFAULT_THINKING_TOKENS, maxThinking)
                            thinkingText = formatTokenCount(next)
                            draft = currentDraft.copy(thinkingTokens = next)
                        } else {
                            thinkingText = ""
                            draft = currentDraft.copy(thinkingTokens = 0)
                        }
                    },
                    onTextChange = { next ->
                        thinkingText = next
                        val parsed = parseTokenInput(next)
                        if (parsed != null && parsed in 1..maxThinking) {
                            draft = currentDraft.copy(thinkingTokens = parsed)
                        }
                    },
                )
            }

            SettingsCard(contentDescription = "Hardware and temperature") {
                ProcessorRow(
                    cpu = currentDraft.cpu,
                    onSelectCpu = { cpu ->
                        if (cpu != currentDraft.cpu) {
                            draft = currentDraft.copy(cpu = cpu)
                        }
                    },
                )
                NovaDivider()

                TemperatureRow(
                    temperature = currentDraft.temperature,
                    onSave = { value ->
                        val rounded = (value * 10.0).roundToInt() / 10.0
                        draft = currentDraft.copy(temperature = rounded)
                    },
                )
            }

            notice?.let { message ->
                Text(
                    text = message,
                    style = NovaType.bodySm,
                    color = NovaColors.destructive,
                )
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NovaPillButton(
                text = "Reset",
                onClick = {
                    draft = defaults
                    contextText = formatTokenCount(defaults.contextTokens)
                    thinkingEnabled = false
                    thinkingText = ""
                },
                style = NovaButtonStyle.Outlined,
                enabled = canReset,
                leadingIcon = GlassIcons.Refresh,
                horizontalPadding = 8.dp,
                modifier = Modifier.weight(1f),
            )
            NovaPillButton(
                text = "Save",
                onClick = {
                    scope.launch {
                        saving = true
                        try {
                            onSave(currentDraft)
                        } finally {
                            saving = false
                        }
                    }
                },
                style = NovaButtonStyle.Primary,
                enabled = hasChanges && isFormValid && !saving,
                leadingIcon = GlassIcons.Save,
                horizontalPadding = 8.dp,
                modifier = Modifier.weight(1f),
            )
        }
    }

    PhoneBrainPromptDialog(phoneBrain)

    if (confirmDelete) {
        NovaDialog(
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

    if (confirmDiscard) {
        NovaDialog(
            title = "Discard changes?",
            onDismiss = { confirmDiscard = false },
            dismissText = "Keep editing",
            confirmText = "Discard",
            onConfirm = {
                confirmDiscard = false
                onBack()
            },
            destructiveConfirm = true,
        )
    }
}

@Composable
private fun SettingsCard(
    contentDescription: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer)
            .padding(24.dp)
            .semantics { this.contentDescription = contentDescription },
        verticalArrangement = Arrangement.spacedBy(24.dp),
        content = content,
    )
}

@Composable
private fun ContextLengthRow(
    text: String,
    error: String?,
    warning: String?,
    onTextChange: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column {
            Text("Context length", style = NovaType.bodyMd, color = NovaColors.onSurface)
            Text(
                "How much of a chat the model remembers.",
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
            )
        }
        TokenPillField(
            value = text,
            onValueChange = onTextChange,
            contentDescription = "Context length",
            keyboardType = KeyboardType.Number,
        )
        val status = error ?: warning
        if (status != null) {
            Text(
                text = status,
                style = NovaType.labelSm,
                color = NovaColors.destructive,
            )
        }
    }
}

@Composable
private fun ProcessorRow(
    cpu: Boolean,
    onSelectCpu: (Boolean) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column {
            Text("Run on GPU or CPU", style = NovaType.bodyMd, color = NovaColors.onSurface)
            Text(
                "GPU can be faster on newer phones. On some phones, such as the Galaxy S22, " +
                    "it gives worse answers: if replies look wrong, choose CPU.",
                style = NovaType.labelSm,
                color = NovaColors.onSurfaceVariant,
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .clip(CircleShape)
                .background(NovaColors.surfaceContainerHigh)
                .padding(4.dp)
                .selectableGroup(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            ProcessorSegment(
                label = "GPU",
                selected = !cpu,
                onClick = { onSelectCpu(false) },
                modifier = Modifier.weight(1f),
            )
            ProcessorSegment(
                label = "CPU",
                selected = cpu,
                onClick = { onSelectCpu(true) },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun ProcessorSegment(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(if (selected) NovaColors.onSurface else Color.Transparent)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = NovaType.labelSm,
            color = if (selected) NovaColors.surface else NovaColors.onSurfaceVariant,
        )
    }
}

@Composable
private fun ThinkingRow(
    enabled: Boolean,
    text: String,
    error: String?,
    onToggle: (Boolean) -> Unit,
    onTextChange: (String) -> Unit,
) {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Thinking", style = NovaType.bodyMd, color = NovaColors.onSurface)
                Text(
                    "Lets the model reason before replying.",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
            NovaSwitch(
                checked = enabled,
                onCheckedChange = onToggle,
                contentDescription = "Thinking",
            )
        }

        if (enabled) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Thinking limit",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
                TokenPillField(
                    value = text,
                    onValueChange = onTextChange,
                    contentDescription = "Thinking limit",
                    keyboardType = KeyboardType.Number,
                )
                if (error != null) {
                    Text(
                        text = error,
                        style = NovaType.labelSm,
                        color = NovaColors.destructive,
                    )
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
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Temperature", style = NovaType.bodyMd, color = NovaColors.onSurface)
                Text(
                    "Lower is steadier; higher is more creative.",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                )
            }
            Text(
                text = String.format(Locale.US, "%.1f", draft),
                style = NovaType.labelLg.copy(fontFeatureSettings = "tnum"),
                color = NovaColors.onSurface,
            )
        }
        NovaSlider(
            value = draft,
            onValueChange = { raw -> draft = ((raw * 10f).roundToInt() / 10f).coerceIn(0f, max) },
            onValueChangeFinished = { onSave(draft.toDouble()) },
            valueRange = 0f..max,
            steps = 14,
        )
    }
}

@Composable
private fun TokenPillField(
    value: String,
    onValueChange: (String) -> Unit,
    contentDescription: String,
    keyboardType: KeyboardType,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainerHigh)
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = NovaType.labelLg.copy(
                color = NovaColors.onSurface,
                fontFeatureSettings = "tnum",
            ),
            cursorBrush = SolidColor(NovaColors.accent),
            keyboardOptions = KeyboardOptions(
                keyboardType = keyboardType,
                imeAction = ImeAction.Done,
            ),
            modifier = Modifier
                .weight(1f)
                .semantics { this.contentDescription = contentDescription },
        )
        Text(
            text = "tokens",
            style = NovaType.labelSm,
            color = NovaColors.onSurfaceVariant,
        )
    }
}

private fun formatTokenCount(tokens: Int): String =
    NumberFormat.getIntegerInstance(Locale.US).format(tokens)
