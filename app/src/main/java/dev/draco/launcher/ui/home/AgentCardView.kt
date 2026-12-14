package dev.draco.launcher.ui.home

import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass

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
                    if (card.canAskCloud && card.cloudName != null) {
                        Spacer(Modifier.height(14.dp))
                        PillButton("Ask ${card.cloudName}", onClick = onAskCloud, primary = true)
                    }
                }

                is AgentCard.Confirm -> {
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
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PillButton("Do it", onClick = onConfirm, primary = true)
                            PillButton("Cancel", onClick = onCancel, primary = false)
                        }
                    }
                }

                is AgentCard.ChooseContact -> {
                    Text("Choose contact", color = g.fg, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    for (option in card.options) {
                        ContactRow(option, enabled = actionable, onClick = { onPickContact(option) })
                        Spacer(Modifier.height(6.dp))
                    }
                    if (actionable) {
                        Spacer(Modifier.height(4.dp))
                        PillButton("Cancel", onClick = onCancel, primary = false)
                    }
                }

                is AgentCard.NeedsPermission -> {
                    Text(card.message, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
                    if (actionable) {
                        Spacer(Modifier.height(14.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PillButton("Allow", onClick = { onRequestPermission(card.permission) }, primary = true)
                            PillButton("Cancel", onClick = onCancel, primary = false)
                        }
                    }
                }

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
    Source.TERMUX_AGY -> "Antigravity (Termux)"
}
