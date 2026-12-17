package dev.draco.launcher.ui.models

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
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.home.PhoneBrainPrompt
import dev.draco.launcher.ui.home.PhoneBrainSettings
import dev.draco.launcher.ui.home.formatModelSize
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoGlow
import dev.draco.launcher.ui.theme.DracoType

/** Shown on a row and in the big-model warning before a download. */
internal const val MAY_NOT_FIT = "This model may not fit in this phone's memory"

internal val CardCornerShape = RoundedCornerShape(28.dp)

internal enum class DracoButtonStyle { Primary, Outlined, Tonal, Destructive, DestructiveInCard }

@Composable
internal fun ModelsScaffold(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(
        modifier
            .fillMaxSize()
            .background(DracoColors.surface),
    ) {
        DracoGlow(Modifier.align(Alignment.BottomCenter))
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
                tint = DracoColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(
                text = title,
                style = DracoType.titleLg,
                color = DracoColors.onSurface,
                modifier = Modifier.semantics { heading() },
            )
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = DracoType.labelSm,
                    color = DracoColors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) trailing()
    }
}

@Composable
internal fun DracoPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: DracoButtonStyle = DracoButtonStyle.Primary,
    enabled: Boolean = true,
    dimWhenDisabled: Boolean = true,
    horizontalPadding: Dp = 16.dp,
    leadingIcon: ImageVector? = null,
) {
    val bg = when (style) {
        DracoButtonStyle.Primary -> DracoColors.primary
        DracoButtonStyle.Outlined -> Color.Transparent
        DracoButtonStyle.Tonal, DracoButtonStyle.DestructiveInCard -> DracoColors.surfaceContainerHigh
        DracoButtonStyle.Destructive -> DracoColors.surfaceContainer
    }
    val fg = when (style) {
        DracoButtonStyle.Primary -> DracoColors.onPrimary
        DracoButtonStyle.Outlined, DracoButtonStyle.Tonal -> DracoColors.onSurface
        DracoButtonStyle.Destructive, DracoButtonStyle.DestructiveInCard -> DracoColors.destructive
    }
    val borderMod = if (style == DracoButtonStyle.Outlined) {
        Modifier.border(1.dp, DracoColors.outline, CircleShape)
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
            style = DracoType.labelLg,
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
            .background(DracoColors.surfaceContainer)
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
                    .background(DracoColors.surfaceContainerHigh),
            ) {
                Box(
                    Modifier
                        .fillMaxHeight()
                        .fillMaxWidth((percent.coerceIn(0, 100)) / 100f)
                        .clip(CircleShape)
                        .background(DracoColors.accent),
                )
            }
            Text(
                text = "$percent%",
                style = DracoType.labelSm.copy(fontFeatureSettings = "tnum"),
                color = DracoColors.onSurfaceVariant,
            )
        }
    } else {
        LinearProgressIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(CircleShape),
            color = DracoColors.accent,
            trackColor = DracoColors.surfaceContainerHigh,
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
            tint = DracoColors.accent,
            modifier = Modifier.size(18.dp),
        )
        Text(
            text = "In use",
            style = DracoType.labelLg,
            color = DracoColors.accent,
        )
    }
}

@Composable
internal fun DracoDialog(
    title: String,
    message: String? = null,
    onDismiss: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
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
                    .background(DracoColors.surfaceContainer)
                    .padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = title,
                        style = DracoType.titleLg,
                        color = DracoColors.onSurface,
                        modifier = Modifier.semantics { heading() },
                    )
                    if (!message.isNullOrEmpty()) {
                        Text(
                            text = message,
                            style = DracoType.bodyMd,
                            color = DracoColors.onSurfaceVariant,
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
                        DracoPillButton(
                            text = dismissText,
                            onClick = onDismiss,
                            style = DracoButtonStyle.Outlined,
                            horizontalPadding = 8.dp,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    DracoPillButton(
                        text = confirmText,
                        onClick = onConfirm,
                        style = if (destructiveConfirm) DracoButtonStyle.DestructiveInCard else DracoButtonStyle.Primary,
                        enabled = confirmEnabled,
                        horizontalPadding = 8.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

@Composable
internal fun DracoDivider() {
    HorizontalDivider(thickness = 1.dp, color = DracoColors.surfaceContainerHigh)
}

@Composable
internal fun DracoSwitch(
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
                .background(if (checked) DracoColors.primary else DracoColors.surfaceContainerHigh)
                .padding(4.dp),
            contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart,
        ) {
            Box(
                Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .background(if (checked) DracoColors.onPrimary else DracoColors.onSurfaceVariant),
            )
        }
    }
}

@Composable
internal fun DracoSlider(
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
            thumbColor = DracoColors.onSurface,
            activeTrackColor = DracoColors.accent,
            inactiveTrackColor = DracoColors.surfaceContainerHigh,
            activeTickColor = Color.Transparent,
            inactiveTickColor = Color.Transparent,
        ),
    )
}

@Composable
internal fun DracoTabChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Box(
        Modifier
            .defaultMinSize(minHeight = 48.dp)
            .clip(CircleShape)
            .background(if (selected) DracoColors.onSurface else Color.Transparent)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = DracoType.labelLg,
            color = if (selected) DracoColors.surface else DracoColors.onSurfaceVariant,
        )
    }
}

@Composable
internal fun DracoFormField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String = "",
    numeric: Boolean = false,
    singleLine: Boolean = true,
    minLines: Int = 1,
    containerColor: Color = DracoColors.surfaceContainer,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    var focused by remember { mutableStateOf(false) }
    val borderColor = if (focused) DracoColors.accent else DracoColors.surfaceContainerHigh
    val textStyle = if (numeric) {
        DracoType.bodyMd.copy(color = DracoColors.onSurface, fontFeatureSettings = "tnum")
    } else {
        DracoType.bodyMd.copy(color = DracoColors.onSurface)
    }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = label,
            style = DracoType.labelLg,
            color = DracoColors.onSurfaceVariant,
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
                        style = DracoType.bodyMd,
                        color = DracoColors.onSurfaceVariant,
                    )
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = singleLine,
                    minLines = minLines,
                    textStyle = textStyle,
                    cursorBrush = SolidColor(DracoColors.accent),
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
internal fun AskDracoBarButton(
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
            .background(DracoColors.surfaceContainer)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = text }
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
            text = text,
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
        PhoneBrainPrompt.LowSpace -> DracoDialog(
            title = "Not enough space",
            message = "Free up storage for this model, then try again.",
            onDismiss = phoneBrain::onDismissPrompt,
            confirmText = "OK",
            onConfirm = phoneBrain::onDismissPrompt,
        )
        is PhoneBrainPrompt.MaybeTooBig -> DracoDialog(
            title = "Large model",
            message = "$MAY_NOT_FIT. You can still download it and try.",
            onDismiss = phoneBrain::onDismissPrompt,
            dismissText = "Cancel",
            confirmText = "Download anyway",
            onConfirm = phoneBrain::onConfirmDownload,
        )
        is PhoneBrainPrompt.MeteredWarning -> {
            val size = model?.sizeBytes?.let(::formatModelSize)
            DracoDialog(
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
        is PhoneBrainPrompt.ConfirmRemove -> DracoDialog(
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
