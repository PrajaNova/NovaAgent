package dev.draco.launcher.ui.home

import androidx.compose.foundation.clickable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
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
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.GlassPill
import dev.draco.launcher.ui.glass.PillStyle
import dev.draco.launcher.ui.theme.LocalGlass
import dev.draco.launcher.voice.VoicePhase
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest

private val WAVEFORM_WEIGHTS = floatArrayOf(0.55f, 1.0f, 0.75f, 0.45f)

/**
 * The glass bar at the bottom of home: "+ Ask Draco…" with a mic. Tapping the text field focuses in
 * place (chat composer mode, keyboard up); long-pressing the pill opens the bar menu.
 *
 * Mic gestures: tapping triggers single-question voice input (or barge-in while speaking); long-pressing
 * enters full-screen Talk mode. Hold-to-talk on the mic button was dropped because it conflicts with
 * long-press for Talk mode.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AgentBar(
    input: TextFieldState,
    focusRequester: FocusRequester,
    composerOpen: Boolean,
    onFocused: () -> Unit,
    onSubmit: () -> Unit,
    onMic: () -> Unit,
    onLongPress: () -> Unit,
    modifier: Modifier = Modifier,
    listening: Boolean = false,
    speaking: Boolean = false,
    voicePhase: VoicePhase = when {
        listening -> VoicePhase.Listening
        speaking -> VoicePhase.Speaking
        else -> VoicePhase.Idle
    },
    voicePartial: String = "",
    voiceLevel: StateFlow<Float>? = null,
    onTalkMode: () -> Unit = {},
    onBargeIn: () -> Unit = onMic,
    onAttach: () -> Unit = {},
) {
    val g = LocalGlass.current
    val style = TextStyle(color = g.fg, fontSize = 15.sp)
    val isListening = voicePhase == VoicePhase.Listening
    val isThinking = voicePhase == VoicePhase.Thinking
    val isSpeaking = voicePhase == VoicePhase.Speaking
    val currentOnMic by rememberUpdatedState(onMic)
    val currentOnTalkMode by rememberUpdatedState(onTalkMode)
    val currentOnBargeIn by rememberUpdatedState(onBargeIn)
    val currentPhase by rememberUpdatedState(voicePhase)
    GlassPill(
        modifier = modifier.fillMaxWidth(),
        style = PillStyle.Glass,
        onLongClick = onLongPress,
        contentPadding = PaddingValues(start = 4.dp, end = 4.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onAttach),
            contentAlignment = Alignment.Center,
        ) {
            Icon(GlassIcons.Plus, contentDescription = "Attach a photo or file", tint = g.fg, modifier = Modifier.size(20.dp))
        }
        Spacer(Modifier.width(4.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            BasicTextField(
                state = input,
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onFocusChanged { if (it.isFocused) onFocused() },
                textStyle = style,
                cursorBrush = SolidColor(g.fg),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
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
                                else -> "Ask Draco…"
                            }
                            val textColor = when {
                                isListening && voicePartial.isNotBlank() -> g.fg
                                isListening || isSpeaking -> g.accent
                                else -> g.fgMuted
                            }
                            Text(
                                placeholder,
                                style = style.copy(color = textColor),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        inner()
                    }
                },
            )
            // While unfocused, catch tap (open composer) and long-press (bar menu) before BasicTextField consumes them.
            if (!composerOpen) {
                Box(
                    Modifier
                        .matchParentSize()
                        .combinedClickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = onFocused,
                            onLongClick = onLongPress,
                        ),
                )
            }
        }
        val activeColor = if (isListening || isSpeaking) g.accent else g.circle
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
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .drawBehind {
                    drawRect(if (isListening) activeColor.copy(alpha = 0.7f + ringAlpha.floatValue * 0.6f) else activeColor)
                }
                .semantics {
                    role = Role.Button
                    contentDescription = when {
                        isListening -> "Stop listening"
                        isSpeaking -> "Stop speaking"
                        else -> "Voice input. Long-press for Talk mode"
                    }
                    onClick {
                        if (currentPhase == VoicePhase.Speaking) currentOnBargeIn() else currentOnMic()
                        true
                    }
                    onLongClick("Start Talk mode") {
                        currentOnTalkMode()
                        true
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (currentPhase == VoicePhase.Speaking) currentOnBargeIn() else currentOnMic()
                        },
                        onLongPress = {
                            currentOnTalkMode()
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            when {
                isThinking -> CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = g.fg,
                )
                isSpeaking -> Icon(
                    GlassIcons.Close,
                    contentDescription = null,
                    tint = g.onAccent,
                    modifier = Modifier.size(16.dp),
                )
                isListening -> VoiceWaveform(levelFlow = voiceLevel, color = g.onAccent)
                else -> Icon(
                    GlassIcons.Mic,
                    contentDescription = null,
                    tint = g.fg,
                    modifier = Modifier.size(18.dp),
                )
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

/**
 * The drawer's light search pill: "Search apps…" (apps-only, no agent/spark button). Enter calls [onSubmit]
 * to open the top match.
 */
@Composable
fun SearchPill(
    input: TextFieldState,
    focusRequester: FocusRequester,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val g = LocalGlass.current
    val style = TextStyle(color = g.onLightCard, fontSize = 15.sp)
    GlassPill(
        modifier = modifier.fillMaxWidth(),
        style = PillStyle.Light,
        contentPadding = PaddingValues(horizontal = 14.dp),
    ) {
        Icon(GlassIcons.Search, contentDescription = null, tint = g.onLightCard.copy(alpha = 0.7f), modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(10.dp))
        BasicTextField(
            state = input,
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            textStyle = style,
            cursorBrush = SolidColor(g.accent),
            lineLimits = TextFieldLineLimits.SingleLine,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Go,
            ),
            onKeyboardAction = { onSubmit() },
            decorator = { inner ->
                Box {
                    if (input.text.isEmpty()) {
                        Text("Search apps…", style = style.copy(color = g.onLightCard.copy(alpha = 0.5f)), maxLines = 1)
                    }
                    inner()
                }
            },
        )
    }
}
