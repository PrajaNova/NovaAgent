package dev.draco.launcher.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.agent.exec.ContactOption
import dev.draco.launcher.ui.chat.Markdown
import dev.draco.launcher.ui.chat.MarkdownView
import dev.draco.launcher.ui.chat.MdBlockList
import dev.draco.launcher.ui.glass.GlassCard
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.GlassPill
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import dev.draco.launcher.voice.VoicePhase
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

/** Pure state helpers for [TalkScreen]. */
object TalkUi {
    fun phaseLabel(phase: VoicePhase): String = when (phase) {
        VoicePhase.Listening -> "Listening"
        VoicePhase.Thinking -> "Thinking"
        VoicePhase.Speaking -> "Speaking"
        VoicePhase.Idle -> "Ready"
    }

    /** Returns the pending actionable card if present, else the latest agent turn from this Talk session. */
    fun latestItem(state: HomeUiState, baseTurnId: Long): ThreadItem.AgentItem? {
        val actionable = state.actionableTurnId?.let { id ->
            state.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == id } as? ThreadItem.AgentItem
        }
        if (actionable != null && isActionableCard(actionable.card)) return actionable
        return state.thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId > baseTurnId } as? ThreadItem.AgentItem
    }

    fun latestUserText(state: HomeUiState, baseTurnId: Long): String? =
        (state.thread.lastOrNull { it is ThreadItem.UserMsg && it.turnId > baseTurnId } as? ThreadItem.UserMsg)?.text

    /** True while an actionable card is visible in [TalkScreen], so tap-to-interrupt stays away from buttons. */
    fun isActionableCardVisible(state: HomeUiState, baseTurnId: Long): Boolean {
        val item = latestItem(state, baseTurnId) ?: return false
        return item.turnId == state.actionableTurnId && isActionableCard(item.card)
    }

    private fun isActionableCard(card: AgentCard): Boolean = when (card) {
        is AgentCard.Confirm,
        is AgentCard.ChooseContact,
        is AgentCard.NeedsPermission,
        -> true
        is AgentCard.Stream -> card.awaitingAnswer
        else -> false
    }
}

/**
 * Full-screen calm voice conversation view in Stitch glass style: animated central orb, phase label,
 * live partial transcript, scrollable markdown reply, and inline tappable Confirm / Permission cards.
 */
@Composable
fun TalkScreen(
    state: HomeUiState,
    baseTurnId: Long,
    voicePhase: VoicePhase,
    voicePartial: String,
    voiceLevel: StateFlow<Float>,
    voiceOutputLevel: StateFlow<Float>,
    voiceMessage: String?,
    onClose: () -> Unit,
    onBargeIn: () -> Unit,
    onTapOrb: () -> Unit,
    onAskCloud: (Long) -> Unit,
    onConfirm: (Long) -> Unit,
    onCancelCard: (Long) -> Unit,
    onPickContact: (Long, ContactOption) -> Unit,
    onRequestPermission: (Long, String) -> Unit,
    onAskGemini: () -> Unit,
    onSendToClaude: (String) -> Unit,
    onPermissionChoice: (Long, PermissionChoice) -> Unit,
    onRetry: (Long) -> Unit,
) {
    val g = LocalGlass.current
    val latestItem = TalkUi.latestItem(state, baseTurnId)
    val latestUser = TalkUi.latestUserText(state, baseTurnId)
    val actionableCardVisible = TalkUi.isActionableCardVisible(state, baseTurnId)
    val tapToInterrupt = voicePhase == VoicePhase.Speaking
    val noRipple = remember { MutableInteractionSource() }

    Box(
        Modifier
            .fillMaxSize()
            .background(g.hazeBase.copy(alpha = 0.72f))
            .interruptTarget(enabled = tapToInterrupt && !actionableCardVisible, interactionSource = noRipple, onClick = onBargeIn)
            .systemBarsPadding()
            .padding(horizontal = 20.dp, vertical = 16.dp),
    ) {
        Column(
            Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .interruptTarget(enabled = tapToInterrupt && actionableCardVisible, interactionSource = noRipple, onClick = onBargeIn),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlassPill(contentPadding = PaddingValues(horizontal = 14.dp)) {
                        Text("Talk", color = g.fg, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(g.circle)
                            .border(1.dp, g.circleBorder, CircleShape)
                            .clickable(role = Role.Button, onClickLabel = "Close talk mode", onClick = onClose)
                            .semantics { contentDescription = "Close talk mode" },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(GlassIcons.Close, contentDescription = null, tint = g.fg, modifier = Modifier.size(18.dp))
                    }
                }

                Spacer(Modifier.height(24.dp))
                TalkOrb(
                    phase = voicePhase,
                    inputLevel = voiceLevel,
                    outputLevel = voiceOutputLevel,
                    onTapThinking = onTapOrb,
                )
            }
            Spacer(Modifier.height(14.dp))
            Text(
                text = TalkUi.phaseLabel(voicePhase),
                color = if (voicePhase == VoicePhase.Listening || voicePhase == VoicePhase.Speaking) g.accent else g.fg,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                },
            )
            if (voicePhase == VoicePhase.Speaking && !actionableCardVisible) {
                Spacer(Modifier.height(4.dp))
                Text("Tap anywhere to interrupt", color = g.fgMuted, fontSize = 12.sp)
            }

            if (voicePhase == VoicePhase.Listening && voicePartial.isNotBlank()) {
                Spacer(Modifier.height(14.dp))
                GlassCard(light = true, modifier = Modifier.fillMaxWidth()) {
                    Text(
                        voicePartial,
                        color = g.onLightCard,
                        fontSize = 15.sp,
                        lineHeight = 20.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    )
                }
            } else if (!latestUser.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                Text(
                    latestUser,
                    color = g.fgMuted,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }

            if (voiceMessage != null) {
                Spacer(Modifier.height(10.dp))
                GlassPill(contentPadding = PaddingValues(horizontal = 14.dp)) {
                    Text(voiceMessage, color = g.fgMuted, fontSize = 13.sp)
                }
            }

            Spacer(Modifier.height(16.dp))
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (latestItem != null) {
                    val actionable = latestItem.turnId == state.actionableTurnId
                    when (val card = latestItem.card) {
                        is AgentCard.Answer -> TalkAnswerCard(
                            card = card,
                            onAskCloud = { onAskCloud(latestItem.turnId) },
                        )
                        else -> AgentCardView(
                            card = card,
                            actionable = actionable,
                            onAskCloud = { onAskCloud(latestItem.turnId) },
                            onConfirm = { onConfirm(latestItem.turnId) },
                            onCancel = { onCancelCard(latestItem.turnId) },
                            onPickContact = { onPickContact(latestItem.turnId, it) },
                            onRequestPermission = { perm -> onRequestPermission(latestItem.turnId, perm) },
                            onAskGemini = onAskGemini,
                            onSendToClaude = onSendToClaude,
                            onPermissionChoice = { onPermissionChoice(latestItem.turnId, it) },
                            onRetry = { onRetry(latestItem.turnId) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TalkAnswerCard(
    card: AgentCard.Answer,
    onAskCloud: () -> Unit,
) {
    val g = LocalGlass.current
    val blocks = remember(card.text) { MdBlockList(Markdown.parse(card.text)) }
    GlassCard(modifier = Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Column(Modifier.padding(16.dp)) {
            if (blocks.items.isNotEmpty()) {
                MarkdownView(blocks)
            } else {
                Text(card.text, color = g.fg, fontSize = 15.sp, lineHeight = 21.sp)
            }
            if (card.moreOnScreen) {
                Spacer(Modifier.height(6.dp))
                Text("More on screen", color = g.fgMuted, fontSize = 12.sp)
            }
            if (card.canAskCloud && card.cloudName != null) {
                Spacer(Modifier.height(14.dp))
                PillButton("Ask ${card.cloudName}", onClick = onAskCloud, primary = true)
            }
        }
    }
}

private fun Modifier.interruptTarget(
    enabled: Boolean,
    interactionSource: MutableInteractionSource,
    onClick: () -> Unit,
): Modifier = if (!enabled) {
    this
} else {
    clickable(
        interactionSource = interactionSource,
        indication = null,
        role = Role.Button,
        onClickLabel = "Interrupt",
        onClick = onClick,
    ).semantics { contentDescription = "Interrupt" }
}

@Composable
private fun TalkOrb(
    phase: VoicePhase,
    inputLevel: StateFlow<Float>,
    outputLevel: StateFlow<Float>,
    onTapThinking: () -> Unit,
) {
    val g = LocalGlass.current
    val noRipple = remember { MutableInteractionSource() }
    val usesBreathe = phase == VoicePhase.Speaking || phase == VoicePhase.Thinking
    val breatheState: State<Float>? = if (usesBreathe) {
        rememberInfiniteTransition(label = "orbPulse").animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1200),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "orbBreathe",
        )
    } else {
        null
    }
    val levelDrive = remember { Animatable(0f) }
    LaunchedEffect(phase, inputLevel, outputLevel) {
        val (flow, gain) = when (phase) {
            VoicePhase.Listening -> inputLevel to 4.5f
            VoicePhase.Speaking -> outputLevel to 3.5f
            else -> null to 0f
        }
        if (flow == null) {
            levelDrive.animateTo(0f, spring(stiffness = 500f, dampingRatio = 0.7f))
        } else {
            flow.collectLatest { raw ->
                levelDrive.animateTo((raw * gain).coerceIn(0f, 1f), spring(stiffness = 500f, dampingRatio = 0.7f))
            }
        }
    }
    val currentDrive = {
        val breathe = breatheState?.value ?: 0f
        when (phase) {
            VoicePhase.Listening -> levelDrive.value
            VoicePhase.Speaking -> maxOf(levelDrive.value, 0.12f + 0.14f * breathe)
            VoicePhase.Thinking -> 0.10f + 0.15f * breathe
            VoicePhase.Idle -> 0f
        }
    }
    val coreColor = when (phase) {
        VoicePhase.Listening, VoicePhase.Speaking -> g.accent
        VoicePhase.Thinking -> g.fg.copy(alpha = 0.35f)
        VoicePhase.Idle -> g.circle
    }

    Box(
        modifier = Modifier
            .size(164.dp)
            .let { base ->
                if (phase == VoicePhase.Thinking) {
                    base
                        .clickable(
                            interactionSource = noRipple,
                            indication = null,
                            role = Role.Button,
                            onClickLabel = "Listen",
                            onClick = onTapThinking,
                        )
                        .semantics { contentDescription = "Cancel thinking and listen" }
                } else {
                    base
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(132.dp)
                .graphicsLayer {
                    val scale = 1f + 0.35f * currentDrive()
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(coreColor.copy(alpha = 0.16f))
                .border(1.dp, g.circleBorder, CircleShape),
        )
        Box(
            Modifier
                .size(92.dp)
                .graphicsLayer {
                    val scale = 1f + 0.18f * currentDrive()
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape)
                .background(coreColor.copy(alpha = 0.75f))
                .border(1.dp, g.circleBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (phase == VoicePhase.Listening) {
                Icon(GlassIcons.Mic, contentDescription = null, tint = g.onAccent, modifier = Modifier.size(28.dp))
            } else {
                Icon(GlassIcons.Spark, contentDescription = null, tint = g.onAccent, modifier = Modifier.size(26.dp))
            }
        }
    }
}
