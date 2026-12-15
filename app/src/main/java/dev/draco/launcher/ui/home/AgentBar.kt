package dev.draco.launcher.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The glass bar at the bottom of home: "✦ Ask Draco…" with a mic. Tapping it focuses the field in place
 * (chat composer mode, keyboard up); long-pressing opens the bar menu. Enter calls [onSubmit].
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
    voiceLevel: Float = 0f,
    onHoldStart: () -> Unit = {},
    onHoldEnd: () -> Unit = {},
    onBargeIn: () -> Unit = onMic,
) {
    val g = LocalGlass.current
    val style = TextStyle(color = g.fg, fontSize = 15.sp)
    val isListening = voicePhase == VoicePhase.Listening
    val isThinking = voicePhase == VoicePhase.Thinking
    val isSpeaking = voicePhase == VoicePhase.Speaking
    val currentOnMic by rememberUpdatedState(onMic)
    val currentOnHoldStart by rememberUpdatedState(onHoldStart)
    val currentOnHoldEnd by rememberUpdatedState(onHoldEnd)
    val currentOnBargeIn by rememberUpdatedState(onBargeIn)
    val currentPhase by rememberUpdatedState(voicePhase)
    GlassPill(
        modifier = modifier.fillMaxWidth(),
        style = PillStyle.Glass,
        onLongClick = onLongPress,
        contentPadding = PaddingValues(start = 16.dp, end = 4.dp),
    ) {
        Icon(GlassIcons.Spark, contentDescription = null, tint = g.fg, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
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
        val ringAlpha = if (isListening) (voiceLevel * 4f).coerceIn(0.15f, 0.5f) else 0f
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (isListening) activeColor.copy(alpha = 0.7f + ringAlpha * 0.6f) else activeColor)
                .semantics {
                    role = Role.Button
                    contentDescription = when {
                        isListening -> "Stop listening"
                        isSpeaking -> "Stop speaking"
                        else -> "Voice input"
                    }
                    onClick {
                        if (currentPhase == VoicePhase.Speaking) currentOnBargeIn() else currentOnMic()
                        true
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            if (currentPhase == VoicePhase.Speaking) {
                                tryAwaitRelease()
                                return@detectTapGestures
                            }
                            var held = false
                            coroutineScope {
                                val holdTimer = launch {
                                    delay(250)
                                    held = true
                                    currentOnHoldStart()
                                }
                                val released = tryAwaitRelease()
                                holdTimer.cancel()
                                if (held) {
                                    currentOnHoldEnd()
                                } else if (released) {
                                    currentOnMic()
                                }
                            }
                        },
                        onTap = {
                            if (currentPhase == VoicePhase.Speaking) currentOnBargeIn()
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
                else -> Icon(
                    GlassIcons.Mic,
                    contentDescription = null,
                    tint = if (isListening) g.onAccent else g.fg,
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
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
