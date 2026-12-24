package com.prajanova.agent.ui.bubble

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.prajanova.agent.platform.accessibility.HandBack
import com.prajanova.agent.platform.accessibility.ScreenTaskUi
import com.prajanova.agent.platform.bubble.BubbleCard
import com.prajanova.agent.platform.bubble.BubbleLook
import com.prajanova.agent.platform.bubble.BubbleStep
import com.prajanova.agent.platform.bubble.BubbleStepState
import com.prajanova.agent.ui.design.BubbleTokens
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.JakartaSans
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.ui.design.novaShadow

/** True when the system turned animations off (Settings › Remove animations): spinners and bars stand still. */
val LocalReduceMotion = staticCompositionLocalOf { false }

/** The bubble's size, and the room its windows leave around it for the shadows. */
val BUBBLE_SIZE = 64.dp
val BUBBLE_SHADOW_PAD = 12.dp
val CARD_SHADOW_PAD = 20.dp
const val CARD_MAX_WIDTH_DP = 380
const val TASK_BAR_MAX_WIDTH_DP = 420

private fun style(size: Int, line: Int, weight: Int, color: Color) = TextStyle(
    fontFamily = JakartaSans,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    color = color,
)

/** Whether the bubble is indigo (listening, speaking, approval) or white. */
private fun BubbleLook.indigo() = this == BubbleLook.Listening || this == BubbleLook.Speaking || this == BubbleLook.Approval

/** The 64 dp bubble for [look]; [outputLevel] (0..1) drives the speaking bars. No gestures or semantics. */
@Composable
fun BubbleButton(look: BubbleLook, outputLevel: Float, modifier: Modifier = Modifier) {
    val indigo = look.indigo()
    Box(
        modifier
            .size(BUBBLE_SIZE)
            .novaShadow(if (indigo) BubbleTokens.shadowIndigo else BubbleTokens.shadowNeutral, CircleShape)
            .clip(CircleShape)
            .background(if (indigo) NovaColors.indigo else NovaColors.surface),
        contentAlignment = Alignment.Center,
    ) {
        val reduce = LocalReduceMotion.current
        val content = when (look) {
            BubbleLook.Listening, BubbleLook.Approval -> 1
            BubbleLook.Speaking -> 2
            BubbleLook.Working -> 3
            else -> 0
        }
        Crossfade(content, animationSpec = if (reduce) snap() else tween(200, easing = FastOutSlowInEasing), label = "bubble") {
            Box(Modifier.size(BUBBLE_SIZE), contentAlignment = Alignment.Center) {
                when (it) {
                    1 -> Icon(GlassIcons.WaveformBold, null, tint = Color.White, modifier = Modifier.size(26.dp))
                    2 -> SpeakingBars(outputLevel)
                    3 -> Spinner(26.dp)
                    else -> Icon(GlassIcons.Logo, null, tint = NovaColors.indigo, modifier = Modifier.size(30.dp))
                }
            }
        }
    }
}

/** The indigo spinner arc, 0.9 s a turn; still under reduce motion. */
@Composable
fun Spinner(size: androidx.compose.ui.unit.Dp, color: Color = NovaColors.indigo) {
    val angle = if (LocalReduceMotion.current) {
        0f
    } else {
        val t = rememberInfiniteTransition(label = "spin")
        val a by t.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "spin-angle")
        a
    }
    Icon(GlassIcons.Spinner, null, tint = color, modifier = Modifier.size(size).rotate(angle))
}

private val BAR_HEIGHTS = floatArrayOf(10f, 20f, 14f)

/** Three white bars, 4 dp wide and 4 dp apart, scaled by [level]; their resting heights under reduce motion. */
@Composable
private fun SpeakingBars(level: Float) {
    val reduce = LocalReduceMotion.current
    val anim = remember { Animatable(1f) }
    LaunchedEffect(level, reduce) {
        val target = if (reduce) 1f else (0.55f + level * 2.5f).coerceIn(0.55f, 1.25f)
        if (reduce) anim.snapTo(target) else anim.animateTo(target, tween(90))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        BAR_HEIGHTS.forEachIndexed { i, h ->
            // The middle bar moves most.
            val scale = if (i == 1) anim.value else 1f + (anim.value - 1f) * 0.6f
            Box(
                Modifier
                    .width(4.dp)
                    .height((h * scale).dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color.White),
            )
        }
    }
}

/** The white card body: 24 dp corners, 18 dp padding, children 12 dp apart, in the float shadow. */
@Composable
private fun CardBody(
    modifier: Modifier = Modifier,
    solid: Boolean = false,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(24.dp)
    val base = modifier
        .fillMaxWidth()
        .novaShadow(BubbleTokens.shadowFloat, shape)
        .clip(shape)
    Column(
        (if (solid) base.background(NovaColors.surface) else base.background(BubbleTokens.cardFill).border(1.dp, BubbleTokens.cardEdge, shape))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) { content() }
}

@Composable
private fun CardHeader(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(GlassIcons.Logo, null, tint = NovaColors.indigo, modifier = Modifier.size(20.dp))
        Box(Modifier.width(10.dp))
        Text(text, style = style(13, 18, 400, NovaColors.muted), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

private fun youSaid(input: String) = if (input.isBlank()) "Working on it" else "You said: \u201c${input.trim()}\u201d"

private enum class PillKind { Filled, Outlined, Tonal, Danger, Dark, Text }

@Composable
private fun Pill(
    text: String,
    kind: PillKind,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    fontSize: Int = 14,
) {
    val shape = RoundedCornerShape(50)
    val (fill, fg) = when (kind) {
        PillKind.Filled -> NovaColors.indigo to Color.White
        PillKind.Outlined -> NovaColors.surface to NovaColors.ink
        PillKind.Tonal -> NovaColors.indigoTint to NovaColors.indigoText
        PillKind.Danger -> NovaColors.danger to Color.White
        PillKind.Dark -> NovaColors.ink to Color.White
        PillKind.Text -> Color.Transparent to NovaColors.indigoText
    }
    val bordered = if (kind == PillKind.Outlined) Modifier.border(1.dp, BubbleTokens.outlineEdge, shape) else Modifier
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(fill)
            .then(bordered)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = if (kind == PillKind.Text) 12.dp else 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = style(fontSize, 20, 600, fg),
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Actions of the card above the bubble. */
class BubbleCardActions(
    val onNo: () -> Unit = {},
    val onOnce: () -> Unit = {},
    val onAlways: () -> Unit = {},
    val onOpenChat: () -> Unit = {},
    val onUndo: () -> Unit = {},
)

/** The card that rises above the bubble, for each [BubbleCard]. */
@Composable
fun BubbleCardView(card: BubbleCard, actions: BubbleCardActions, modifier: Modifier = Modifier) {
    val reduce = LocalReduceMotion.current
    val rise = remember(card::class) { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(card::class) { if (!reduce) rise.animateTo(1f, tween(200, easing = FastOutSlowInEasing)) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val m = modifier.graphicsLayer {
        alpha = rise.value
        translationY = with(density) { (8.dp * (1f - rise.value)).toPx() }
    }
    when (card) {
        is BubbleCard.Listening -> ListeningCard(card, m)
        is BubbleCard.Working -> WorkingCard(card, m)
        is BubbleCard.Confirm -> ConfirmCard(card, actions, m)
        is BubbleCard.Result -> ResultCard(card, actions, m)
    }
}

@Composable
private fun ListeningCard(card: BubbleCard.Listening, modifier: Modifier) {
    CardBody(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        CardHeader("Listening…")
        val empty = card.transcript.isBlank()
        Text(
            if (empty) "Go ahead, I'm listening." else card.transcript,
            style = style(18, 26, 500, if (empty) NovaColors.faint else NovaColors.ink),
        )
    }
}

@Composable
private fun WorkingCard(card: BubbleCard.Working, modifier: Modifier) {
    CardBody(modifier) {
        CardHeader(youSaid(card.input))
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val steps = card.steps.ifEmpty { listOf(BubbleStep("Working on it", BubbleStepState.Running)) }
            steps.forEach { StepRow(it) }
        }
    }
}

@Composable
private fun StepRow(step: BubbleStep) {
    val prefix = when (step.state) {
        BubbleStepState.Done -> "Done"
        BubbleStepState.Running -> "Now"
        BubbleStepState.Todo -> "Next"
    }
    Row(
        Modifier.clearAndSetSemantics { contentDescription = "$prefix: ${step.label}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        when (step.state) {
            BubbleStepState.Done -> Icon(GlassIcons.CheckLine, null, tint = NovaColors.success, modifier = Modifier.size(16.dp))
            BubbleStepState.Running -> Spinner(16.dp)
            BubbleStepState.Todo -> Box(Modifier.size(16.dp).border(2.dp, BubbleTokens.stepRing, CircleShape))
        }
        Text(
            step.label,
            style = if (step.state == BubbleStepState.Running) style(14, 20, 500, NovaColors.ink) else style(14, 20, 400, NovaColors.muted),
        )
    }
}

@Composable
private fun ConfirmCard(card: BubbleCard.Confirm, actions: BubbleCardActions, modifier: Modifier) {
    CardBody(modifier.semantics { paneTitle = "Confirm card"; isTraversalGroup = true }, solid = true) {
        CardHeader(youSaid(card.input))
        Text(card.title, style = style(17, 24, 600, NovaColors.ink))
        card.lines.forEach { Text(it, style = style(14, 20, 400, NovaColors.muted)) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (card.danger) {
                Pill("Keep it", PillKind.Outlined, actions.onNo, Modifier.weight(1f))
                Pill(card.verb, PillKind.Danger, actions.onOnce, Modifier.weight(1f))
            } else {
                Pill("No", PillKind.Outlined, actions.onNo, Modifier.weight(1f))
                Pill("${card.verb} once", PillKind.Filled, actions.onOnce, Modifier.weight(1f))
            }
        }
        val always = card.alwaysLabel
        if (always != null && !card.danger) {
            Pill(always, PillKind.Tonal, actions.onAlways, Modifier.fillMaxWidth(), fontSize = 13)
        }
    }
}

@Composable
private fun ResultCard(card: BubbleCard.Result, actions: BubbleCardActions, modifier: Modifier) {
    CardBody(modifier.semantics { liveRegion = LiveRegionMode.Polite }) {
        CardHeader(if (card.failed) "Could not finish" else "Done")
        Text(card.text, style = style(16, 24, 400, NovaColors.ink), maxLines = 8, overflow = TextOverflow.Ellipsis)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedLite("Open chat", actions.onOpenChat, Modifier.weight(1f))
            card.undoLabel?.let { Pill(it, PillKind.Text, actions.onUndo, Modifier.weight(1f)) }
        }
    }
}

/** DESIGN.md `button-outlined`: 80% white with a 1 dp line-strong ring. */
@Composable
private fun OutlinedLite(text: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(50)
    Box(
        modifier
            .heightIn(min = 48.dp)
            .clip(shape)
            .background(NovaColors.liteEdge)
            .border(1.dp, NovaColors.lineStrong, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = style(14, 20, 600, NovaColors.ink), textAlign = TextAlign.Center)
    }
}

/** The ✕ the bubble is dropped on to close it: white, bigger and red while the bubble is over it. */
@Composable
fun CloseTargetView(over: Boolean) {
    Box(
        Modifier
            .size(if (over) 72.dp else 56.dp)
            .novaShadow(BubbleTokens.shadowNeutral, CircleShape)
            .clip(CircleShape)
            .background(if (over) NovaColors.danger else NovaColors.surface),
        contentAlignment = Alignment.Center,
    ) {
        Icon(GlassIcons.Close, null, tint = if (over) Color.White else NovaColors.ink, modifier = Modifier.size(28.dp))
    }
}

/** The screen-control bar over the app a screen task drives (board TaskRunning). */
@Composable
fun TaskBarView(ui: ScreenTaskUi, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(24.dp)
    Row(
        modifier
            .widthIn(max = TASK_BAR_MAX_WIDTH_DP.dp)
            .fillMaxWidth()
            .novaShadow(BubbleTokens.shadowFloat, shape)
            .clip(shape)
            .background(BubbleTokens.cardFill)
            .border(1.dp, BubbleTokens.cardEdge, shape)
            .padding(start = 16.dp, top = 12.dp, end = 12.dp, bottom = 12.dp)
            .semantics(mergeDescendants = false) { paneTitle = "NovaAgent is working"; isTraversalGroup = true },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Spinner(20.dp)
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Text(
                if (ui.step > 0) "Screen control \u00b7 step ${ui.step}" else "Screen control",
                style = style(12, 16, 400, NovaColors.muted),
            )
            Text(ui.label, style = style(15, 22, 500, NovaColors.ink), maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Pill("Stop", PillKind.Dark, onStop)
    }
}

/** The card a paused screen task shows: the user does this step (board HandBack). */
@Composable
fun HandBackView(reason: HandBack, onStop: () -> Unit, onContinue: () -> Unit, modifier: Modifier = Modifier) {
    CardBody(modifier.widthIn(max = CARD_MAX_WIDTH_DP.dp).semantics { paneTitle = "Screen control paused" }) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(NovaColors.indigoTint),
                contentAlignment = Alignment.Center,
            ) {
                Icon(GlassIcons.Hand, null, tint = NovaColors.indigo, modifier = Modifier.size(18.dp))
            }
            Column {
                Text("Screen control paused", style = style(12, 16, 400, NovaColors.muted))
                Text(reason.title, style = style(17, 24, 600, NovaColors.ink))
            }
        }
        Text(reason.text, style = style(14, 20, 400, NovaColors.ink2))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedLite("Stop task", onStop, Modifier.weight(1f))
            Pill("Continue", PillKind.Filled, onContinue, Modifier.weight(1f))
        }
    }
}
