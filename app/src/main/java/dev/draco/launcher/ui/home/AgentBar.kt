package dev.draco.launcher.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.theme.DracoColors
import dev.draco.launcher.ui.theme.DracoType
import dev.draco.launcher.voice.VoicePhase
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

private val WAVEFORM_WEIGHTS = floatArrayOf(0.55f, 1.0f, 0.75f, 0.45f)

/**
 * The bottom input bar: "+", "Ask Draco", mic button (single-question voice input / barge-in),
 * and waveform button (starts Talk mode).
 */
@Composable
fun AgentBar(
    input: TextFieldState,
    focusRequester: FocusRequester,
    composerOpen: Boolean,
    onFocused: () -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    modifier: Modifier = Modifier,
    voicePhase: VoicePhase = VoicePhase.Idle,
    voicePartial: String = "",
    voiceLevel: StateFlow<Float>? = null,
    onTalkMode: () -> Unit = {},
    onBargeIn: () -> Unit = onMic,
    onAttach: () -> Unit = {},
    replyRunning: Boolean = false,
    canStop: Boolean = false,
    onStop: () -> Unit = {},
) {
    val textStyle = DracoType.bodyLg.copy(color = DracoColors.onSurface)
    val isListening = voicePhase == VoicePhase.Listening
    val isThinking = voicePhase == VoicePhase.Thinking
    val isSpeaking = voicePhase == VoicePhase.Speaking
    val currentOnMic by rememberUpdatedState(onMic)
    val currentOnBargeIn by rememberUpdatedState(onBargeIn)
    val currentOnFocused by rememberUpdatedState(onFocused)
    val currentOnTalkMode by rememberUpdatedState(onTalkMode)
    val currentPhase by rememberUpdatedState(voicePhase)
    var wasReplyRunning by remember { mutableStateOf(replyRunning) }
    var talkCooldown by remember { mutableStateOf(false) }
    if (replyRunning) {
        wasReplyRunning = true
        talkCooldown = false
    } else if (wasReplyRunning) {
        wasReplyRunning = false
        talkCooldown = true
    }
    LaunchedEffect(talkCooldown) {
        if (talkCooldown) {
            delay(700L)
            talkCooldown = false
        }
    }
    val currentTalkCooldown by rememberUpdatedState(talkCooldown)
    val hasText = input.text.isNotBlank()
    val showMic = !replyRunning || isListening || isSpeaking
    val shape = if (hasText) RoundedCornerShape(28.dp) else CircleShape

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 80.dp)
            .clip(shape)
            .background(DracoColors.surfaceContainer)
            .clickable(
                enabled = !composerOpen,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFocused,
            )
            .padding(
                horizontal = if (hasText) 24.dp else 16.dp,
                vertical = if (hasText) 16.dp else 0.dp,
            ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .align(if (hasText) Alignment.TopStart else Alignment.CenterStart)
                .padding(
                    start = if (hasText) 0.dp else 52.dp,
                    end = if (hasText) 0.dp else if (showMic) 104.dp else 52.dp,
                    bottom = if (hasText) 56.dp else 0.dp,
                ),
            contentAlignment = Alignment.CenterStart,
        ) {
            BasicTextField(
                state = input,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onFocusChanged { if (it.isFocused) onFocused() },
                textStyle = textStyle,
                cursorBrush = SolidColor(if (hasText) DracoColors.accent else DracoColors.onSurface),
                lineLimits = TextFieldLineLimits.MultiLine(maxHeightInLines = 6),
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.Sentences,
                    autoCorrectEnabled = true,
                    imeAction = ImeAction.Send,
                ),
                onKeyboardAction = { onSubmit() },
                decorator = { inner ->
                    Box {
                        if (input.text.isEmpty()) {
                            val placeholder = when {
                                isListening && voicePartial.isNotBlank() -> voicePartial
                                isListening -> "Listening…"
                                isThinking -> "Thinking…"
                                isSpeaking -> "Speaking…"
                                else -> "Ask Draco"
                            }
                            val textColor = when {
                                isListening && voicePartial.isNotBlank() -> DracoColors.onSurface
                                isListening || isSpeaking -> DracoColors.accent
                                else -> DracoColors.onSurfaceVariant
                            }
                            Text(
                                placeholder,
                                style = textStyle.copy(color = textColor),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            // Keep unfocused tap opening the composer cleanly before BasicTextField consumes it.
            if (!composerOpen) {
                Box(
                    Modifier
                        .matchParentSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { currentOnFocused() })
                        },
                )
            }
        }

        val ringAlpha = remember { mutableFloatStateOf(0f) }
        LaunchedEffect(isListening, voiceLevel) {
            if (!isListening || voiceLevel == null) {
                ringAlpha.floatValue = 0f
                return@LaunchedEffect
            }
            voiceLevel.collect { raw ->
                ringAlpha.floatValue = (raw * 4f).coerceIn(0.15f, 0.5f)
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(if (hasText) Alignment.BottomCenter else Alignment.Center),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .offset(x = if (hasText) (-8).dp else 0.dp)
                    .size(48.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onAttach),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    GlassIcons.Plus,
                    contentDescription = "Add attachment",
                    tint = DracoColors.onSurface,
                    modifier = Modifier.size(26.dp),
                )
            }

            Spacer(Modifier.weight(1f))

            if (showMic) {
                Box(
                    Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .drawBehind {
                            when {
                                isListening -> drawRect(DracoColors.primary.copy(alpha = (0.7f + ringAlpha.floatValue * 0.6f).coerceAtMost(1f)))
                                isSpeaking -> drawRect(DracoColors.primary)
                            }
                        }
                        .semantics {
                            role = Role.Button
                            contentDescription = when {
                                isListening -> "Stop listening"
                                isSpeaking -> "Stop speaking"
                                else -> "Voice input"
                            }
                        }
                        .clickable(role = Role.Button) {
                            if (currentPhase == VoicePhase.Speaking) currentOnBargeIn() else currentOnMic()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    when {
                        isThinking -> CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.dp,
                            color = DracoColors.onSurface,
                        )
                        isSpeaking -> Icon(
                            GlassIcons.Close,
                            contentDescription = null,
                            tint = DracoColors.onPrimary,
                            modifier = Modifier.size(20.dp),
                        )
                        isListening -> VoiceWaveform(levelFlow = voiceLevel, color = DracoColors.onPrimary)
                        else -> Icon(
                            GlassIcons.Mic,
                            contentDescription = null,
                            tint = DracoColors.onSurface,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }

                Spacer(Modifier.width(4.dp))
            }

            val showStop = replyRunning && !hasText
            val primaryEnabled = !showStop || canStop
            val primaryClick = when {
                hasText -> onSubmit
                showStop -> onStop
                else -> {
                    { if (!currentTalkCooldown) currentOnTalkMode() }
                }
            }
            val primaryDescription = when {
                hasText -> "Send message"
                showStop -> "Stop generating"
                else -> "Start voice conversation"
            }
            Box(
                Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(DracoColors.primary)
                    .clickable(enabled = primaryEnabled, role = Role.Button, onClick = primaryClick)
                    .semantics {
                        contentDescription = primaryDescription
                    },
                contentAlignment = Alignment.Center,
            ) {
                when {
                    hasText -> Icon(
                        GlassIcons.ArrowUp,
                        contentDescription = null,
                        tint = DracoColors.onPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                    showStop -> Box(
                        Modifier
                            .size(14.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(DracoColors.onPrimary),
                    )
                    else -> Icon(
                        GlassIcons.Waveform,
                        contentDescription = null,
                        tint = DracoColors.onPrimary,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun VoiceWaveform(levelFlow: StateFlow<Float>?, color: Color) {
    val normAnim = remember { Animatable(0.12f) }
    LaunchedEffect(levelFlow) {
        if (levelFlow == null) {
            normAnim.snapTo(0.12f)
            return@LaunchedEffect
        }
        levelFlow.collectLatest { level ->
            normAnim.animateTo((level * 5f).coerceIn(0.12f, 1f), tween(durationMillis = 80))
        }
    }
    Box(
        Modifier
            .size(width = 16.dp, height = 16.dp)
            .drawBehind {
                val norm = normAnim.value
                val barWidth = 2.5.dp.toPx()
                val gap = 2.dp.toPx()
                val radius = CornerRadius(barWidth / 2f, barWidth / 2f)
                for (i in WAVEFORM_WEIGHTS.indices) {
                    val h = (4f + 12f * norm * WAVEFORM_WEIGHTS[i]).dp.toPx()
                    val x = i * (barWidth + gap)
                    val y = (size.height - h) / 2f
                    drawRoundRect(
                        color = color,
                        topLeft = Offset(x, y),
                        size = Size(barWidth, h),
                        cornerRadius = radius,
                    )
                }
            },
    )
}
