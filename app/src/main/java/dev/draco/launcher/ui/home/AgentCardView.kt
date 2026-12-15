package dev.draco.launcher.ui.home

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.TurnAction
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.ui.chat.MarkdownView
import dev.draco.launcher.ui.chat.MediaCardsList
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import kotlinx.coroutines.delay

/** Light glass bubble echoing the user's message (Stitch agent-command reference). */
@Composable
fun UserBubble(text: String, modifier: Modifier = Modifier) {
    val g = LocalGlass.current
    GlassCard(
        light = true,
        shape = RoundedCornerShape(20.dp),
        modifier = modifier.widthIn(max = 320.dp),
    ) {
        Text(
            text = text,
            color = g.onLightCard,
            fontSize = 15.sp,
            lineHeight = 20.sp,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}

/** Dark frosted glass result card for every [AgentCard] variant. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentCardView(
    card: AgentCard,
    actionable: Boolean,
    onAskCloud: () -> Unit,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    onPickContact: (ContactOption) -> Unit,
    onRequestPermission: (String) -> Unit,
    onAskGemini: () -> Unit,
    onSendToClaude: (String) -> Unit,
    modifier: Modifier = Modifier,
    onRetry: () -> Unit = {},
    onFailureAction: (TurnAction) -> Unit = {},
) {
    val g = LocalGlass.current
    val compact = (card is AgentCard.Done && card.collapsed) || card is AgentCard.Status
    GlassCard(modifier = modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(
                horizontal = if (compact) 14.dp else 16.dp,
                vertical = if (compact) 10.dp else 16.dp,
            ),
        ) {
            when (card) {
                is AgentCard.Working -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = g.accent,
                        )
                        Spacer(Modifier.width(12.dp))
                        Text(card.label, color = g.fg, fontSize = 15.sp)
                    }
                }

                is AgentCard.Done -> {
                    if (card.collapsed) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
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
                        Row(verticalAlignment = Alignment.Top) {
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

                is AgentCard.Status -> {
                    Text(card.text, color = g.fgMuted, fontSize = 13.sp)
                }

                is AgentCard.Answer -> {
                    Text(
                        sourceLabel(card.source),
                        color = g.fgMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(card.text, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
                    if (card.moreOnScreen) {
                        Spacer(Modifier.height(6.dp))
                        Text("More on screen", color = g.fgMuted, fontSize = 12.sp)
                    }
                    if (card.canAskCloud && card.cloudName != null) {
                        Spacer(Modifier.height(14.dp))
                        PillButton("Ask ${card.cloudName}", onClick = onAskCloud, primary = true)
                    }
                }

                is AgentCard.Confirm ->
                    ConfirmBody(card, actionable, onConfirm, onCancel, armed = rememberTapArmed(card, card.shownAtMs))

                is AgentCard.ChooseContact -> ChooseContactBody(
                    card, actionable, onPickContact, onCancel, armed = rememberTapArmed(card, card.shownAtMs),
                )

                is AgentCard.NeedsPermission -> NeedsPermissionBody(
                    card, actionable, onRequestPermission, onCancel, armed = rememberTapArmed(card, card.shownAtMs),
                )

                is AgentCard.Stream -> StreamCardBody(
                    card = card,
                    actionable = actionable,
                    onConfirm = onConfirm,
                    onCancel = onCancel,
                    onPickContact = onPickContact,
                    onRequestPermission = onRequestPermission,
                    onRetry = onRetry,
                    onFailureAction = onFailureAction,
                )

                is AgentCard.Fallback -> {
                    Text(card.message, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
                    Spacer(Modifier.height(14.dp))
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        PillButton("Ask Gemini", onClick = onAskGemini, primary = true)
                        PillButton("Send to Claude", onClick = { onSendToClaude(card.input) }, primary = false)
                    }
                }
            }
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

private fun sourceLabel(source: Source): String = when (source) {
    Source.LOCAL -> "Draco"
    Source.NANO -> "Gemini Nano"
    Source.CLOUD_CLAUDE -> "Claude"
    Source.CLOUD_GEMINI -> "Gemini"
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
    Text("Confirm", color = g.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
    Spacer(Modifier.height(6.dp))
    for (line in card.lines) {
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
@OptIn(ExperimentalLayoutApi::class)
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
) {
    val g = LocalGlass.current

    val statusLine = card.status ?: if (card.running && card.blocks.items.isEmpty() && card.toolCard == null) "Working…" else null
    if (statusLine != null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (card.running) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.5.dp, color = g.accent)
                Spacer(Modifier.width(8.dp))
            }
            Text(statusLine, color = g.fgMuted, fontSize = 13.sp)
        }
        Spacer(Modifier.height(8.dp))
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

    val hasVisibleText = card.blocks.items.isNotEmpty() || (!card.running && card.text.isNotBlank())
    if (card.blocks.items.isNotEmpty()) {
        MarkdownView(card.blocks)
    } else if (!card.running && card.text.isNotBlank()) {
        Text(card.text, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
    }

    if (card.moreOnScreen) {
        Spacer(Modifier.height(6.dp))
        Text("More on screen", color = g.fgMuted, fontSize = 12.sp)
    }

    if (card.media.isNotEmpty()) {
        if (hasVisibleText || statusLine != null) {
            Spacer(Modifier.height(10.dp))
        }
        MediaCardsList(card.media)
    }

    card.failed?.let { failure ->
        if (hasVisibleText) Spacer(Modifier.height(10.dp))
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
    if (card.running && card.toolCard == null) {
        Spacer(Modifier.height(10.dp))
        Text(
            "Stop",
            color = g.fgMuted,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .border(1.dp, g.fg.copy(alpha = 0.25f), RoundedCornerShape(50))
                .clickable(role = Role.Button, onClick = onCancel)
                .padding(horizontal = 12.dp, vertical = 5.dp),
        )
    }
}

private fun actionLabel(action: TurnAction): String = when (action) {
    TurnAction.OPEN_PHONE_BRAIN_SETTINGS -> "Open Settings"
}
