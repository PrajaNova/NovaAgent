package com.prajanova.agent.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.core.BuiltInModels
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.voice.Markdown
import com.prajanova.agent.voice.MdBlockList
import com.prajanova.agent.ui.design.GlassCard
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.PillButton
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.ui.design.LocalGlass
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import java.util.Locale
import uniffi.nova_ffi.ReplyStats
import uniffi.nova_ffi.formatReplyStats
import com.prajanova.agent.voice.permissionClockMs

private val UserBubbleShape = RoundedCornerShape(28.dp)
private val ReplyCardShape = RoundedCornerShape(28.dp)

/** User message bubble in the thread. */
@Composable
fun UserBubble(text: String, modifier: Modifier = Modifier, attachment: String? = null) {
    Box(
        modifier = modifier
            .layout { measurable, constraints ->
                val maxW = if (constraints.hasBoundedWidth) {
                    (constraints.maxWidth * 0.82f).roundToInt()
                } else {
                    constraints.maxWidth
                }
                val placeable = measurable.measure(
                    constraints.copy(
                        minWidth = minOf(constraints.minWidth, maxW),
                        maxWidth = minOf(constraints.maxWidth, maxW),
                    ),
                )
                layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
            }
            .clip(UserBubbleShape)
            .background(NovaColors.surfaceContainerLow)
            .padding(horizontal = 24.dp, vertical = 16.dp),
    ) {
        Text(
            text = if (attachment == null) text else "[$attachment]\n$text",
            style = NovaType.bodyMd,
            color = NovaColors.onSurface,
        )
    }
}

/** Renders an [AgentCard] inline on the background or in a card for interactive prompts. */
@Composable
fun AgentCardView(
    card: AgentCard,
    actionable: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onPickContact: (ContactOption) -> Unit,
    onRequestPermission: (String) -> Unit,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit = {},
    onFailureAction: (TurnAction) -> Unit = {},
    inChat: Boolean = false,
    isLatest: Boolean = false,
    readingAloud: Boolean = false,
    onReadAloud: (String) -> Unit = {},
    onStopReading: () -> Unit = {},
) {
    val g = LocalGlass.current
    when (card) {
        is AgentCard.Confirm -> GlassCard(modifier = modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                ConfirmBody(card, actionable, onConfirm, onCancel, armed = rememberTapArmed(card, card.shownAtMs))
            }
        }

        is AgentCard.ChooseContact -> GlassCard(modifier = modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                ChooseContactBody(card, actionable, onPickContact, onCancel, armed = rememberTapArmed(card, card.shownAtMs))
            }
        }

        is AgentCard.NeedsPermission -> GlassCard(modifier = modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                NeedsPermissionBody(card, actionable, onRequestPermission, onCancel, armed = rememberTapArmed(card, card.shownAtMs))
            }
        }

        is AgentCard.Working -> Row(
            modifier = modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            WaitingRow(status = card.label, modifier = Modifier.weight(1f))
            if (!inChat && card.canStop && actionable) {
                Spacer(Modifier.width(12.dp))
                StopPill(onCancel)
            }
        }

        is AgentCard.Done -> {
            if (card.collapsed) {
                Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(16.dp)
                            .clip(CircleShape)
                            .background(g.circle),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Check,
                            contentDescription = null,
                            tint = g.fgMuted,
                            modifier = Modifier.size(10.dp),
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        card.text,
                        color = g.fgMuted,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else {
                Row(modifier = modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Box(
                        Modifier
                            .padding(top = 2.dp)
                            .size(22.dp)
                            .clip(CircleShape)
                            .background(g.accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Check,
                            contentDescription = null,
                            tint = g.onAccent,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Text(
                        card.text,
                        color = g.fg,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        lineHeight = 21.sp,
                    )
                }
            }
        }

        is AgentCard.Status -> Text(
            text = card.text,
            style = NovaType.bodyMd,
            color = NovaColors.onSurfaceVariant,
            modifier = modifier.fillMaxWidth(),
        )

        is AgentCard.Answer -> {
            val blocks = remember(card.text) { MdBlockList(Markdown.parse(card.text)) }
            val hasText = card.text.isNotBlank()
            if (hasText || card.moreOnScreen) {
                ReplyCard(
                    rawText = card.text,
                    showActions = inChat && hasText,
                    showDisclaimer = inChat && isLatest && hasText,
                    readingAloud = readingAloud,
                    onReadAloud = onReadAloud,
                    onStopReading = onStopReading,
                    modifier = modifier,
                ) {
                    if (hasText) {
                        SelectionContainer(Modifier.padding(horizontal = 16.dp)) {
                            if (blocks.items.isNotEmpty()) {
                                MarkdownView(blocks)
                            } else {
                                Text(card.text, style = NovaType.bodyMd, color = NovaColors.onSurface)
                            }
                        }
                    }
                    if (card.moreOnScreen) {
                        Text(
                            "More on screen",
                            style = NovaType.labelSm,
                            color = NovaColors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp),
                        )
                    }
                }
            }
        }

        is AgentCard.Stream -> Column(modifier = modifier.fillMaxWidth()) {
            StreamCardBody(
                card = card,
                actionable = actionable,
                onConfirm = onConfirm,
                onCancel = onCancel,
                onPickContact = onPickContact,
                onRequestPermission = onRequestPermission,
                onRetry = onRetry,
                onFailureAction = onFailureAction,
                inChat = inChat,
                isLatest = isLatest,
                readingAloud = readingAloud,
                onReadAloud = onReadAloud,
                onStopReading = onStopReading,
            )
        }

        is AgentCard.Fallback -> Text(
            card.message,
            color = g.fg,
            fontSize = 15.sp,
            lineHeight = 21.sp,
            modifier = modifier.fillMaxWidth(),
        )
    }
}

private fun isUsefulStatus(text: String): Boolean =
    text.isNotBlank() && text != "Thinking…" && text != "Working…"

@Composable
private fun WaitingRow(status: String, modifier: Modifier = Modifier) {
    val useful = isUsefulStatus(status)
    Row(
        modifier = modifier
            .padding(vertical = 8.dp)
            .semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
                if (!useful) contentDescription = "NovaAgent is thinking"
            },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        WaitingDots()
        if (useful) {
            Spacer(Modifier.width(12.dp))
            Text(
                text = status,
                style = NovaType.bodyMd,
                color = NovaColors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun WaitingDots() {
    val phase by rememberInfiniteTransition(label = "waitingDots").animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "waitingDotsPhase",
    )
    val dotCount = 3
    val dotSize = 8.dp
    val gap = 6.dp
    val dim = NovaColors.onSurfaceVariant.copy(alpha = 0.6f)
    Canvas(Modifier.size(width = dotSize * dotCount + gap * (dotCount - 1), height = dotSize)) {
        val radius = dotSize.toPx() / 2f
        val step = (dotSize + gap).toPx()
        for (i in 0 until dotCount) {
            val wave = 0.5f + 0.5f * cos(2f * PI.toFloat() * (phase - i / 3f))
            val color = if (wave >= 0.5f) {
                lerp(NovaColors.onSurfaceVariant, NovaColors.onSurface, (wave - 0.5f) * 2f)
            } else {
                lerp(dim, NovaColors.onSurfaceVariant, wave * 2f)
            }
            drawCircle(
                color = color,
                radius = radius,
                center = Offset(radius + i * step, radius),
            )
        }
    }
}

@Composable
private fun ContactRow(option: ContactOption, enabled: Boolean, onClick: () -> Unit) {
    val g = LocalGlass.current
    val base = Modifier
        .fillMaxWidth()
        .clip(RoundedCornerShape(14.dp))
        .background(g.circle)
        .let { if (enabled) it.clickable(role = Role.Button, onClick = onClick) else it.alpha(0.45f) }
        .padding(horizontal = 14.dp, vertical = 10.dp)
    Row(
        base,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                if (option.label.isNotBlank()) "${option.name} · ${option.label}" else option.name,
                color = g.fg,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
            )
            Text(option.number, color = g.fgMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

private val RiskyRed = Color(0xFFE5484D)

@Composable
private fun rememberTapArmed(key: Any?, shownAtMs: Long): Boolean {
    var armed by remember(key, shownAtMs) {
        mutableStateOf(permissionClockMs() - shownAtMs >= PERMISSION_ARM_MS)
    }
    LaunchedEffect(key, shownAtMs) {
        val wait = shownAtMs + PERMISSION_ARM_MS - permissionClockMs()
        if (wait > 0) delay(wait)
        armed = true
    }
    return armed
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ConfirmBody(
    card: AgentCard.Confirm,
    actionable: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    armed: Boolean = true,
) {
    val g = LocalGlass.current
    Text(card.title, color = g.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))
    card.lines.forEach { line ->
        Text(
            if (card.lines.size > 1) "• $line" else line,
            color = g.fg,
            fontSize = 15.sp,
            lineHeight = 21.sp,
        )
    }
    if (actionable) {
        Spacer(Modifier.height(14.dp))
        val buttons = Modifier.alpha(if (armed) 1f else 0.4f)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PillButton("Do it", onClick = { if (armed) onConfirm() }, modifier = buttons, primary = !card.cancelPrimary)
            PillButton("Cancel", onClick = { if (armed) onCancel() }, modifier = buttons, primary = card.cancelPrimary)
        }
    }
}

@Composable
private fun ChooseContactBody(
    card: AgentCard.ChooseContact,
    actionable: Boolean,
    onPickContact: (ContactOption) -> Unit,
    onCancel: () -> Unit,
    armed: Boolean = true,
) {
    val g = LocalGlass.current
    Text("Choose contact", color = g.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(8.dp))
    for (option in card.options) {
        ContactRow(option, enabled = actionable && armed, onClick = { if (armed) onPickContact(option) })
        Spacer(Modifier.height(6.dp))
    }
    if (actionable) {
        Spacer(Modifier.height(4.dp))
        PillButton(
            "Cancel",
            onClick = { if (armed) onCancel() },
            modifier = Modifier.alpha(if (armed) 1f else 0.4f),
            primary = false,
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NeedsPermissionBody(
    card: AgentCard.NeedsPermission,
    actionable: Boolean,
    onRequestPermission: (String) -> Unit,
    onCancel: () -> Unit,
    armed: Boolean = true,
) {
    val g = LocalGlass.current
    Text(card.message, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
    if (actionable) {
        Spacer(Modifier.height(14.dp))
        val buttons = Modifier.alpha(if (armed) 1f else 0.4f)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            PillButton("Allow", onClick = { if (armed) onRequestPermission(card.permission) }, modifier = buttons, primary = true)
            PillButton("Cancel", onClick = { if (armed) onCancel() }, modifier = buttons, primary = false)
        }
    }
}

/** Body of a streamed turn: status, tool card, text, file cards, failure. */
@Composable
private fun StreamCardBody(
    card: AgentCard.Stream,
    actionable: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onPickContact: (ContactOption) -> Unit,
    onRequestPermission: (String) -> Unit,
    onRetry: () -> Unit,
    onFailureAction: (TurnAction) -> Unit,
    inChat: Boolean,
    isLatest: Boolean,
    readingAloud: Boolean,
    onReadAloud: (String) -> Unit,
    onStopReading: () -> Unit,
) {
    val g = LocalGlass.current

    val statusLine = card.status ?: if (card.running && card.blocks.items.isEmpty() && card.toolCard == null) "Working…" else null
    val hasVisibleText = card.blocks.items.isNotEmpty() || (!card.running && card.text.isNotBlank())
    val hasText = card.text.isNotBlank()
    val hasBelowStatus = card.toolCard != null ||
        hasVisibleText ||
        card.moreOnScreen ||
        card.media.isNotEmpty() ||
        card.failed != null ||
        (!inChat && card.running && card.toolCard == null)
    if (statusLine != null) {
        if (card.running) {
            WaitingRow(status = statusLine)
        } else {
            Text(statusLine, style = NovaType.bodyMd, color = NovaColors.onSurfaceVariant)
        }
        if (hasBelowStatus) Spacer(Modifier.height(8.dp))
    }

    card.toolCard?.let { tool ->
        val shape = RoundedCornerShape(16.dp)
        Column(
            Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(g.circle)
                .border(1.dp, g.circleBorder, shape)
                .padding(12.dp),
        ) {
            val toolActionable = actionable && card.running
            val armed = rememberTapArmed(tool, card.toolCardShownAtMs)
            when (tool) {
                is AgentCard.Confirm -> ConfirmBody(tool, toolActionable, onConfirm, onCancel, armed = armed)
                is AgentCard.ChooseContact -> ChooseContactBody(tool, toolActionable, onPickContact, onCancel, armed = armed)
                is AgentCard.NeedsPermission -> NeedsPermissionBody(tool, toolActionable, onRequestPermission, onCancel, armed = armed)
                else -> Unit
            }
            if (card.queuedTools > 0 && toolActionable) {
                Spacer(Modifier.height(8.dp))
                Text(
                    if (card.queuedTools == 1) "1 more request waiting" else "${card.queuedTools} more requests waiting",
                    color = g.fgMuted,
                    fontSize = 12.sp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
    }

    if (hasVisibleText) {
        val showActions = inChat && !card.running && card.failed == null && hasText
        ReplyCard(
            rawText = card.text,
            showActions = showActions,
            showDisclaimer = showActions && isLatest,
            readingAloud = readingAloud,
            onReadAloud = onReadAloud,
            onStopReading = onStopReading,
            stats = card.stats,
        ) {
            SelectionContainer(Modifier.padding(horizontal = 16.dp)) {
                if (card.blocks.items.isNotEmpty()) {
                    MarkdownView(card.blocks)
                } else {
                    Text(card.text, style = NovaType.bodyMd, color = NovaColors.onSurface)
                }
            }
            if (card.moreOnScreen) {
                Text(
                    "More on screen",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
            if (card.media.isNotEmpty()) {
                MediaCardsList(card.media, Modifier.padding(horizontal = 16.dp))
            }
        }
    } else {
        if (card.moreOnScreen) {
            Text("More on screen", style = NovaType.labelSm, color = NovaColors.onSurfaceVariant)
            if (card.media.isNotEmpty()) Spacer(Modifier.height(10.dp))
        }
        if (card.media.isNotEmpty()) {
            MediaCardsList(card.media)
        }
    }

    card.failed?.let { failure ->
        if (hasVisibleText || card.media.isNotEmpty() || card.moreOnScreen) Spacer(Modifier.height(10.dp))
        Text(failure.message, color = g.fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        failure.action?.let { action ->
            Spacer(Modifier.height(10.dp))
            PillButton(actionLabel(action), onClick = { onFailureAction(action) }, primary = true)
        }
        if (failure.retryable) {
            Spacer(Modifier.height(10.dp))
            PillButton("Retry", onClick = onRetry, primary = failure.action == null)
        }
    }

    // Stop while running; hidden while a tool card waits (Cancel is the answer there).
    if (!inChat && card.running && card.toolCard == null) {
        Spacer(Modifier.height(10.dp))
        StopPill(onCancel)
    }
}

@Composable
private fun ReplyCard(
    rawText: String,
    showActions: Boolean,
    showDisclaimer: Boolean,
    readingAloud: Boolean,
    onReadAloud: (String) -> Unit,
    onStopReading: () -> Unit,
    modifier: Modifier = Modifier,
    stats: ReplyStats? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(ReplyCardShape)
            .background(NovaColors.surfaceContainer)
            .border(1.dp, NovaColors.surfaceContainerHigh, ReplyCardShape)
            .padding(vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        content()
        if (showActions) {
            AnswerActionsRow(
                rawText = rawText,
                readingAloud = readingAloud,
                onReadAloud = onReadAloud,
                onStopReading = onStopReading,
            )
            if (stats != null) {
                ReplyStatsLine(stats)
            }
            if (showDisclaimer) {
                Text(
                    text = "NovaAgent can make mistakes.",
                    style = NovaType.labelSm,
                    color = NovaColors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }
        }
    }
}

@Composable
private fun ReplyStatsLine(stats: ReplyStats) {
    val text = remember(stats) { formatReplyStats(stats) }
    val description = remember(stats) { replyStatsContentDescription(stats) }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val innerWidth = (maxWidth - 16.dp).coerceAtLeast(0.dp)
        val buttonWidth = minOf(48.dp, innerWidth / 7)
        val iconStart = 8.dp + ((buttonWidth - 18.dp) / 2).coerceAtLeast(0.dp)
        Text(
            text = text,
            style = NovaType.labelSm,
            color = NovaColors.onSurfaceVariant,
            modifier = Modifier
                .padding(start = iconStart, end = 16.dp)
                .semantics { contentDescription = description },
        )
    }
}

internal fun replyStatsContentDescription(stats: ReplyStats): String {
    val tokenWord = if (stats.outTokens == 1u) "token" else "tokens"
    val totalMs = stats.prefillMs + stats.decodeMs
    val secs = totalMs.toDouble() / 1000.0
    val timeText = if (totalMs < 10_000uL) {
        String.format(Locale.US, "%.1f seconds", secs)
    } else {
        val whole = Math.round(secs)
        val secWord = if (whole == 1L) "second" else "seconds"
        "$whole $secWord"
    }
    val speedText = if (stats.decodeMs > 0uL && stats.outTokens > 0u) {
        val tps = stats.outTokens.toDouble() * 1000.0 / stats.decodeMs.toDouble()
        String.format(Locale.US, ", %.1f tokens per second", tps)
    } else {
        ""
    }
    return "Reply took ${stats.outTokens} $tokenWord$speedText, $timeText"
}

@Composable
private fun AnswerActionsRow(
    rawText: String,
    readingAloud: Boolean,
    onReadAloud: (String) -> Unit,
    onStopReading: () -> Unit,
) {
    val context = LocalContext.current
    var copyTick by remember(rawText) { mutableIntStateOf(0) }
    val copied = copyTick > 0
    var redoMenuOpen by remember(rawText) { mutableStateOf(false) }

    LaunchedEffect(copyTick) {
        if (copyTick > 0) {
            delay(1500L)
            copyTick = 0
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
    ) {
        val buttonWidth = minOf(48.dp, maxWidth / 7)
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ActionIconButton(GlassIcons.ThumbUp, "Good response", buttonWidth, enabled = false)
                ActionIconButton(GlassIcons.ThumbDown, "Bad response", buttonWidth, enabled = false)
                Box {
                    ActionIconButton(
                        icon = GlassIcons.Refresh,
                        contentDescription = "Redo response",
                        width = buttonWidth,
                        onClickLabel = if (redoMenuOpen) "Close redo menu" else "Open redo menu",
                        expanded = redoMenuOpen,
                        onClick = { redoMenuOpen = !redoMenuOpen },
                    )
                    RedoMenu(
                        expanded = redoMenuOpen,
                        onDismiss = { redoMenuOpen = false },
                    )
                }
                ActionIconButton(
                    icon = GlassIcons.Share,
                    contentDescription = "Share response",
                    width = buttonWidth,
                    onClick = { context.shareText(rawText) },
                )
                ActionIconButton(
                    icon = if (copied) GlassIcons.Check else GlassIcons.Copy,
                    contentDescription = if (copied) "Copied" else "Copy response",
                    width = buttonWidth,
                    announcePolite = copied,
                    onClick = {
                        context.copyPlainText(rawText)
                        copyTick++
                    },
                )
                ActionIconButton(GlassIcons.MoreHoriz, "More actions", buttonWidth, enabled = false)
            }
            ActionIconButton(
                icon = if (readingAloud) GlassIcons.Stop else GlassIcons.VolumeUp,
                contentDescription = if (readingAloud) "Stop reading" else "Read aloud",
                width = buttonWidth,
                onClick = { if (readingAloud) onStopReading() else onReadAloud(rawText) },
            )
        }
    }
}

@Composable
private fun ActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    width: Dp,
    enabled: Boolean = true,
    announcePolite: Boolean = false,
    onClickLabel: String? = null,
    expanded: Boolean? = null,
    onClick: () -> Unit = {},
) {
    Box(
        modifier = Modifier
            .size(width = width, height = 48.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled, role = Role.Button, onClickLabel = onClickLabel, onClick = onClick)
            .semantics {
                this.contentDescription = contentDescription
                if (announcePolite) liveRegion = LiveRegionMode.Polite
                if (expanded != null) stateDescription = if (expanded) "Expanded" else "Collapsed"
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = NovaColors.onSurface,
            modifier = Modifier.size(18.dp),
        )
    }
}

private fun Context.copyPlainText(text: String) {
    val cm = getSystemService(ClipboardManager::class.java) ?: return
    cm.setPrimaryClip(ClipData.newPlainText("Response", text))
}

internal fun Context.shareText(text: String) {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    val chooser = Intent.createChooser(send, null).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    try {
        startActivity(chooser)
    } catch (_: ActivityNotFoundException) {
    } catch (_: SecurityException) {
    }
}

@Composable
private fun StopPill(onClick: () -> Unit) {
    val g = LocalGlass.current
    Text(
        "Stop",
        color = g.fgMuted,
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .border(1.dp, g.fg.copy(alpha = 0.25f), RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

private fun actionLabel(action: TurnAction): String = when (action) {
    TurnAction.OPEN_PHONE_BRAIN_SETTINGS -> "Open Settings"
    TurnAction.USE_DEFAULT_MODEL -> "Use ${BuiltInModels.LIGHTEST.name}"
}
