package com.prajanova.agent.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.runtime.produceState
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.platform.attach.Attachment
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.NovaType
import com.prajanova.agent.voice.VoicePhase
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

private val WAVEFORM_WEIGHTS = floatArrayOf(0.55f, 1.0f, 0.75f, 0.45f)

/**
 * The bottom input bar: "+", "Ask NovaAgent", mic button (single-question voice input / barge-in),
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
    placeholderText: String = "Ask NovaAgent",
    attachContentDescription: String = "Add attachment",
    attachment: Attachment? = null,
    attachmentIsNew: Boolean = false,
    attaching: Boolean = false,
    onRemoveAttachment: () -> Unit = {},
    /** False when the main model can't hear: the mic is hidden. */
    micAvailable: Boolean = true,
) {
    val textStyle = NovaType.bodyLg.copy(color = NovaColors.onSurface)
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
    val showAttachments = attaching || (attachment != null && attachmentIsNew)
    val expanded = hasText || showAttachments
    val buttons = agentBarButtons(micAvailable, hasText, replyRunning, isListening, isSpeaking)
    val showMic = buttons.mic
    val shape = if (expanded) RoundedCornerShape(28.dp) else CircleShape

    Box(
        modifier = modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 80.dp)
            .clip(shape)
            .background(NovaColors.surfaceContainer)
            .clickable(
                enabled = !composerOpen,
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onFocused,
            )
            .padding(
                horizontal = 16.dp,
                vertical = if (expanded) 16.dp else 0.dp,
            ),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Box(Modifier.fillMaxWidth()) {
                if (showAttachments) {
                    val tiles = listOfNotNull(
                        when {
                            attaching -> ComposerTile.Opening
                            attachment != null && attachmentIsNew -> ComposerTile.Ready(attachment)
                            else -> null
                        },
                    )
                    ComposerAttachmentRow(
                        tiles = tiles,
                        onRemove = onRemoveAttachment,
                        modifier = Modifier.padding(bottom = 16.dp),
                    )
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .defaultMinSize(minHeight = if (expanded) 0.dp else 80.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(if (expanded) Alignment.TopStart else Alignment.CenterStart)
                        .padding(
                            start = if (expanded) 0.dp else 52.dp,
                            end = if (expanded) 0.dp else if (showMic) 104.dp else if (buttons.primary) 52.dp else 0.dp,
                            bottom = if (expanded) 64.dp else 0.dp,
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
                        cursorBrush = SolidColor(if (expanded) NovaColors.accent else NovaColors.onSurface),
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
                                        else -> placeholderText
                                    }
                                    val textColor = when {
                                        isListening && voicePartial.isNotBlank() -> NovaColors.onSurface
                                        isListening || isSpeaking -> NovaColors.accent
                                        else -> NovaColors.onSurfaceVariant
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
                        .align(if (expanded) Alignment.BottomCenter else Alignment.Center),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier
                            .offset(x = if (expanded) (-8).dp else 0.dp)
                            .size(48.dp)
                            .clip(CircleShape)
                            .clickable(role = Role.Button, onClick = onAttach),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            GlassIcons.Plus,
                            contentDescription = attachContentDescription,
                            tint = NovaColors.onSurface,
                            modifier = Modifier.size(26.dp),
                        )
                    }

                    Spacer(Modifier.weight(1f))

                    if (showAttachments) {
                        Row(
                            modifier = Modifier
                                .defaultMinSize(minHeight = 48.dp)
                                .clip(CircleShape)
                                .clickable(enabled = false, role = Role.Button, onClick = {})
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text("Auto", style = NovaType.labelLg, color = NovaColors.onSurface)
                            Icon(
                                GlassIcons.ChevronDown,
                                contentDescription = null,
                                tint = NovaColors.onSurfaceVariant,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                        Spacer(Modifier.width(4.dp))
                    }

                    if (showMic) {
                        Box(
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .drawBehind {
                                    when {
                                        isListening -> drawRect(NovaColors.primary.copy(alpha = (0.7f + ringAlpha.floatValue * 0.6f).coerceAtMost(1f)))
                                        isSpeaking -> drawRect(NovaColors.primary)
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
                                    color = NovaColors.onSurface,
                                )
                                isSpeaking -> Icon(
                                    GlassIcons.Close,
                                    contentDescription = null,
                                    tint = NovaColors.onPrimary,
                                    modifier = Modifier.size(20.dp),
                                )
                                isListening -> VoiceWaveform(levelFlow = voiceLevel, color = NovaColors.onPrimary)
                                else -> Icon(
                                    GlassIcons.Mic,
                                    contentDescription = null,
                                    tint = NovaColors.onSurface,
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
                    if (buttons.primary) Box(
                        Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(NovaColors.primary)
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
                                tint = NovaColors.onPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                            showStop -> Box(
                                Modifier
                                    .size(14.dp)
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(NovaColors.onPrimary),
                            )
                            else -> Icon(
                                GlassIcons.Waveform,
                                contentDescription = null,
                                tint = NovaColors.onPrimary,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Which of the agent bar's round buttons show: the mic, and send / stop / talk mode. */
internal data class AgentBarButtons(val mic: Boolean, val primary: Boolean)

/** Without a model that hears ([micAvailable] false) the mic and talk mode go; send and stop stay. */
internal fun agentBarButtons(
    micAvailable: Boolean,
    hasText: Boolean,
    replyRunning: Boolean,
    isListening: Boolean,
    isSpeaking: Boolean,
) = AgentBarButtons(
    mic = micAvailable && (!replyRunning || isListening || isSpeaking),
    primary = hasText || replyRunning || micAvailable,
)

private val AttachmentTileShape = RoundedCornerShape(24.dp)

private sealed interface ComposerTile {
    data object Opening : ComposerTile
    data class Ready(val attachment: Attachment) : ComposerTile
}

@Composable
private fun ComposerAttachmentRow(
    tiles: List<ComposerTile>,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (tile in tiles) {
            when (tile) {
                ComposerTile.Opening -> Box(
                    modifier = Modifier
                        .size(88.dp)
                        .clip(AttachmentTileShape)
                        .background(NovaColors.surfaceContainerHigh),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = NovaColors.accent,
                    )
                }
                is ComposerTile.Ready -> AttachmentTile(tile.attachment, onRemove)
            }
        }
    }
}

@Composable
private fun AttachmentTile(
    attachment: Attachment,
    onRemove: () -> Unit,
) {
    val isPicture = attachment.kind == Attachment.Kind.PICTURE
    val containerColor = if (isPicture) NovaColors.surfaceContainerHigh else NovaColors.surfaceContainerLow
    Box(
        modifier = Modifier
            .size(88.dp)
            .clip(AttachmentTileShape)
            .background(containerColor),
    ) {
        if (isPicture) {
            val targetPx = with(LocalDensity.current) { 88.dp.roundToPx() }
            val thumbnail by produceState<Bitmap?>(initialValue = null, attachment.file, targetPx) {
                value = withContext(Dispatchers.IO) { decodeThumbnail(attachment.file, targetPx) }
            }
            thumbnail?.let { bmp ->
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = attachment.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(8.dp),
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    fileTypeLabel(attachment),
                    style = NovaType.labelSm.copy(fontWeight = FontWeight.Medium),
                    color = NovaColors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(end = 28.dp),
                )
                Text(
                    attachment.name,
                    style = NovaType.labelSm.copy(lineHeight = 15.sp),
                    color = NovaColors.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        TileRemoveButton(
            name = attachment.name,
            containerColor = if (isPicture) NovaColors.surface.copy(alpha = 0.8f) else NovaColors.surfaceContainerHigh,
            onRemove = onRemove,
            modifier = Modifier.align(Alignment.TopEnd),
        )
    }
}

@Composable
private fun TileRemoveButton(
    name: String,
    containerColor: Color,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clickable(role = Role.Button, onClick = onRemove)
            .semantics { contentDescription = "Remove $name" },
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 6.dp, end = 6.dp)
                .size(24.dp)
                .clip(CircleShape)
                .background(containerColor),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Close,
                contentDescription = null,
                tint = NovaColors.onSurface,
                modifier = Modifier.size(14.dp),
            )
        }
    }
}

private fun fileTypeLabel(attachment: Attachment): String = when (attachment.kind) {
    Attachment.Kind.PDF -> "PDF"
    Attachment.Kind.TEXT -> attachment.name
        .substringAfterLast('.', "")
        .trim()
        .uppercase(Locale.US)
        .ifEmpty { "TEXT" }
    Attachment.Kind.PICTURE -> ""
}

private fun decodeThumbnail(file: File, maxPx: Int): Bitmap? {
    if (maxPx <= 0 || !file.isFile || !file.canRead()) return null
    return try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= maxPx && opts.outHeight / (sample * 2) >= maxPx) {
            sample *= 2
        }
        opts.inSampleSize = sample
        opts.inJustDecodeBounds = false
        BitmapFactory.decodeFile(file.absolutePath, opts)
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Exception) {
        null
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
