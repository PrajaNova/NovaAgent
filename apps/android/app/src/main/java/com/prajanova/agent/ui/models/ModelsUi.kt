package com.prajanova.agent.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.core.PhoneBrainPrompt
import com.prajanova.agent.core.PhoneBrainSettings
import com.prajanova.agent.core.formatModelSize
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaGlow
import com.prajanova.agent.ui.design.NovaType

/** Shown on a row and in the big-model warning before a download. */
internal const val MAY_NOT_FIT = "This model may not fit in this phone's memory"

internal val CardCornerShape = RoundedCornerShape(28.dp)

internal enum class NovaButtonStyle { Primary, Outlined, Tonal, Destructive, DestructiveInCard }

@Composable
internal fun ModelsScaffold(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(NovaColors.surface),
    ) {
        NovaGlow(Modifier.align(Alignment.BottomCenter))
        Column(
            Modifier
                .fillMaxSize()
                .systemBarsPadding(),
            content = content,
        )
    }
}

@Composable
internal fun ModelsHeader(
    title: String,
    onBack: () -> Unit,
    subtitle: String? = null,
    backEnabled: Boolean = true,
    navigationIcon: ImageVector = GlassIcons.ArrowBack,
    navigationDescription: String = "Back",
    trailing: (@Composable RowScope.() -> Unit)? = null,
    titleMaxLines: Int = Int.MAX_VALUE,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .clickable(enabled = backEnabled, role = Role.Button, onClick = onBack),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                navigationIcon,
                contentDescription = navigationDescription,
                tint = NovaColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = NovaType.titleLg,
                color = NovaColors.onSurface,
                maxLines = titleMaxLines,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) trailing()
    }
}

@Composable
internal fun NovaPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: NovaButtonStyle = NovaButtonStyle.Primary,
    enabled: Boolean = true,
    dimWhenDisabled: Boolean = true,
    horizontalPadding: Dp = 16.dp,
    leadingIcon: ImageVector? = null,
) {
    val bg = when (style) {
        NovaButtonStyle.Primary -> NovaColors.primary
        NovaButtonStyle.Outlined -> Color.Transparent
        NovaButtonStyle.Tonal, NovaButtonStyle.DestructiveInCard -> NovaColors.surfaceContainerHigh
        NovaButtonStyle.Destructive -> NovaColors.surfaceContainer
    }
    val fg = when (style) {
        NovaButtonStyle.Primary -> NovaColors.onPrimary
        NovaButtonStyle.Outlined, NovaButtonStyle.Tonal -> NovaColors.onSurface
        NovaButtonStyle.Destructive, NovaButtonStyle.DestructiveInCard -> NovaColors.destructive
    }
    val borderMod = if (style == NovaButtonStyle.Outlined) {
        Modifier.border(1.dp, NovaColors.outline, CircleShape)
    } else {
        Modifier
    }
    Row(
        modifier = modifier
            .defaultMinSize(minHeight = 48.dp)
            .alpha(if (enabled || !dimWhenDisabled) 1f else 0.4f)
            .clip(CircleShape)
            .background(bg)
            .then(borderMod)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = horizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (leadingIcon != null) {
            Icon(
                leadingIcon,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(
            text = text,
            style = NovaType.labelLg,
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun ModelRowCard(
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val clickMod = if (onClick != null) {
        Modifier.clickable(role = Role.Button, onClick = onClick)
    } else {
        Modifier
    }
    Column(
        Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 48.dp)
            .clip(CardCornerShape)
            .background(NovaColors.surfaceContainer)
            .then(clickMod)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        content = content,
    )
}

@Composable
internal fun ModelDownloadProgress(percent: Int?) {
    if (percent != null) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .height(6.dp)
                    .clip(CircleShape)
                    .background(NovaColors.surfaceContainerHigh),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth((percent.coerceIn(0, 100)) / 100f)
                        .clip(CircleShape)
                        .background(NovaColors.accent),
                )
            }
            Text(
                text = "$percent%",
                style = NovaType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = NovaColors.onSurfaceVariant,
            )
        }
    } else {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape),
            color = NovaColors.accent,
            trackColor = NovaColors.surfaceContainerHigh,
        )
    }
}

@Composable
internal fun ModelInUseBadge() {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(
            GlassIcons.CheckCircle,
            contentDescription = null,
            tint = NovaColors.accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "In use",
            style = NovaType.labelLg,
            color = NovaColors.accent,
        )
    }
}

@Composable
internal fun NovaDialog(
    title: String,
    message: String? = null,
    onDismiss: () -> Unit,
    confirmText: String? = null,
    onConfirm: () -> Unit = {},
    dismissText: String? = null,
    destructiveConfirm: Boolean = false,
    confirmEnabled: Boolean = true,
    body: (@Composable ColumnScope.() -> Unit)? = null,
) {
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
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = title,
                        style = NovaType.titleLg,
                        color = NovaColors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!message.isNullOrEmpty()) {
                        Text(
                            text = message,
                            style = NovaType.bodyMd,
                            color = NovaColors.onSurfaceVariant,
                        )
                    }
                }
                if (body != null) body()
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (dismissText != null) {
                        NovaPillButton(
                            text = dismissText,
                            onClick = onDismiss,
                            style = NovaButtonStyle.Outlined,
                            horizontalPadding = 8.dp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (confirmText != null) {
                        NovaPillButton(
                            text = confirmText,
                            onClick = onConfirm,
                            style = if (destructiveConfirm) NovaButtonStyle.DestructiveInCard else NovaButtonStyle.Primary,
                            enabled = confirmEnabled,
                            horizontalPadding = 8.dp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun NovaDivider() {
    HorizontalDivider(thickness = 1.dp, color = NovaColors.surfaceContainerHigh)
}

@Composable
internal fun NovaSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    contentDescription: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Box(
        modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .toggleable(
                value = checked,
                enabled = enabled,
                role = Role.Switch,
                onValueChange = onCheckedChange,
            )
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .width(48.dp)
                .height(28.dp)
                .clip(CircleShape)
                .background(if (checked) NovaColors.primary else NovaColors.surfaceContainerHigh)
                .padding(4.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(if (checked) NovaColors.onPrimary else NovaColors.onSurfaceVariant),
            )
        }
    }
}

@Composable
internal fun NovaSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: (() -> Unit)? = null,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    modifier: Modifier = Modifier,
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        onValueChangeFinished = onValueChangeFinished,
        valueRange = valueRange,
        steps = steps,
        modifier = modifier,
        colors = SliderDefaults.colors(
            thumbColor = NovaColors.onSurface,
            activeTrackColor = NovaColors.accent,
            inactiveTrackColor = NovaColors.surfaceContainerHigh,
            activeTickColor = Color.Transparent,
            inactiveTickColor = Color.Transparent,
        ),
    )
}

@Composable
internal fun NovaTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(if (selected) NovaColors.onSurface else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = NovaType.labelLg,
            color = if (selected) NovaColors.surface else NovaColors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun NovaFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    numeric: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    containerColor: Color = NovaColors.surfaceContainer,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor = if (focused) NovaColors.accent else NovaColors.surfaceContainerHigh
    val textStyle = if (numeric) {
        NovaType.bodyMd.copy(color = NovaColors.onSurface, fontFeatureSettings = "tnum")
    } else {
        NovaType.bodyMd.copy(color = NovaColors.onSurface)
    }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = NovaType.labelLg,
            color = NovaColors.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        Row(
            Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .clip(CardCornerShape)
                .background(containerColor)
                .border(1.dp, borderColor, CardCornerShape)
                .padding(start = 16.dp, end = if (trailing != null) 4.dp else 16.dp),
            verticalAlignment = if (singleLine) Alignment.CenterVertically else Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(
                Modifier
                    .weight(1f)
                    .padding(vertical = if (singleLine) 12.dp else 16.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty() && placeholder.isNotEmpty()) {
                    Text(
                        text = placeholder,
                        style = NovaType.bodyMd,
                        color = NovaColors.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = singleLine,
                    minLines = minLines,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(NovaColors.accent),
                    visualTransformation = visualTransformation,
                    keyboardOptions = keyboardOptions,
                    modifier = Modifier
                        .fillMaxWidth()
                        .onFocusChanged { focused = it.isFocused },
                )
            }
            if (trailing != null) {
                Box(
                    Modifier.padding(end = if (numeric) 12.dp else 0.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    trailing()
                }
            }
        }
    }
}

@Composable
internal fun AskNovaBarButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    Row(
        modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 80.dp)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = text }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                GlassIcons.Plus,
                contentDescription = null,
                tint = NovaColors.onSurface,
                modifier = Modifier.size(26.dp),
            )
        }
        Text(
            text = text,
            style = NovaType.bodyLg,
            color = NovaColors.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 4.dp),
        )
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(
                GlassIcons.Mic,
                contentDescription = null,
                tint = NovaColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Spacer(Modifier.width(4.dp))
        Box(
            Modifier
                .size(48.dp)
                .clip(CircleShape)
                .background(NovaColors.primary),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Waveform,
                contentDescription = null,
                tint = NovaColors.onPrimary,
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

@Composable
internal fun PhoneBrainPromptDialog(phoneBrain: PhoneBrainSettings) {
    val prompt by phoneBrain.prompt.collectAsState()
    val rows by phoneBrain.rows.collectAsState()
    val activePrompt = prompt ?: return
    val targetId = when (activePrompt) {
        PhoneBrainPrompt.LowSpace -> null
        is PhoneBrainPrompt.MaybeTooBig -> activePrompt.id
        is PhoneBrainPrompt.MeteredWarning -> activePrompt.id
        is PhoneBrainPrompt.ConfirmRemove -> activePrompt.id
    }
    val model = targetId?.let { id -> rows.firstOrNull { it.model.id == id }?.model }
    when (activePrompt) {
        PhoneBrainPrompt.LowSpace -> NovaDialog(
            title = "Not enough space",
            message = "Free up storage for this model, then try again.",
            onDismiss = phoneBrain::onDismissPrompt,
            confirmText = "OK",
            onConfirm = phoneBrain::onDismissPrompt,
        )
        is PhoneBrainPrompt.MaybeTooBig -> NovaDialog(
            title = "Large model",
            message = "$MAY_NOT_FIT. You can still download it and try.",
            onDismiss = phoneBrain::onDismissPrompt,
            dismissText = "Cancel",
            confirmText = "Download anyway",
            onConfirm = phoneBrain::onConfirmDownload,
        )
        is PhoneBrainPrompt.MeteredWarning -> {
            val size = model?.sizeBytes?.let(::formatModelSize)
            NovaDialog(
                title = "Download on mobile data?",
                message = if (size != null) {
                    "This model is $size and will use your mobile data plan."
                } else {
                    "This model will use your mobile data plan."
                },
                onDismiss = phoneBrain::onDismissPrompt,
                dismissText = "Wait for Wi-Fi",
                confirmText = "Download anyway",
                onConfirm = phoneBrain::onConfirmDownload,
            )
        }
        is PhoneBrainPrompt.ConfirmRemove -> NovaDialog(
            title = "Remove ${model?.name.orEmpty()}?",
            message = "Its downloaded file is deleted too.",
            onDismiss = phoneBrain::onDismissPrompt,
            dismissText = "Cancel",
            confirmText = "Remove",
            onConfirm = phoneBrain::onConfirmRemove,
            destructiveConfirm = true,
        )
    }
}
