package dev.draco.launcher.ui.home

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.GlassPill
import dev.draco.launcher.ui.glass.PillStyle
import dev.draco.launcher.ui.theme.LocalGlass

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
) {
    val g = LocalGlass.current
    val style = TextStyle(color = g.fg, fontSize = 15.sp)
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
                            Text(
                                when {
                                    listening -> "Listening…"
                                    speaking -> "Speaking…"
                                    else -> "Ask Draco…"
                                },
                                style = style.copy(color = if (listening) g.accent else g.fgMuted),
                                maxLines = 1,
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
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .background(if (listening || speaking) g.accent else g.circle)
                .clickable(role = Role.Button, onClickLabel = "Voice input", onClick = onMic),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Mic,
                contentDescription = if (listening) "Stop listening" else "Voice input",
                tint = if (listening || speaking) g.onAccent else g.fg,
                modifier = Modifier.size(18.dp),
            )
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
