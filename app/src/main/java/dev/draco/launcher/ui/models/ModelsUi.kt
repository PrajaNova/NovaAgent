package dev.draco.launcher.ui.models

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.home.MAY_NOT_FIT
import dev.draco.launcher.ui.home.PhoneBrainPrompt
import dev.draco.launcher.ui.home.PhoneBrainSettings
import dev.draco.launcher.ui.home.formatModelSize
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoGlow
import dev.draco.launcher.ui.theme.DracoType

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
                GlassIcons.ArrowBack,
                contentDescription = "Back",
                tint = DracoColors.onSurface,
                modifier = Modifier.size(20.dp),
            )
        }
        Column {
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
    }
}

@Composable
internal fun DracoPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: DracoButtonStyle = DracoButtonStyle.Primary,
    enabled: Boolean = true,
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
            .alpha(if (enabled) 1f else 0.4f)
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
    message: String,
    onDismiss: () -> Unit,
    confirmText: String,
    onConfirm: () -> Unit,
    dismissText: String? = null,
    destructiveConfirm: Boolean = false,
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
                    Text(
                        text = message,
                        style = DracoType.bodyMd,
                        color = DracoColors.onSurfaceVariant,
                    )
                }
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
                        horizontalPadding = 8.dp,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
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
