package com.prajanova.agent.ui.bubble

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.prajanova.agent.R
import com.prajanova.agent.platform.bubble.BubbleController
import com.prajanova.agent.platform.bubble.BubbleLook
import com.prajanova.agent.platform.bubble.Outline
import com.prajanova.agent.host.phone.ScreenOutline
import com.prajanova.agent.ui.design.GlassIcons
import com.prajanova.agent.ui.design.NovaColors
import com.prajanova.agent.voice.VoiceController
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.platform.bubble.BubbleOverlayHandle
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import com.prajanova.agent.platform.accessibility.NovaAccessibilityService

/**
 * Hosts the two `TYPE_ACCESSIBILITY_OVERLAY` windows (full-screen element outlines and the draggable
 * voice bubble) inside `NovaAccessibilityService`. Must only be called on the main thread.
 */
class BubbleOverlay(
    private val context: Context,
    private val bubbleProvider: () -> BubbleController,
    private val bubbleIfCreated: () -> BubbleController?,
    private val voiceIfCreated: () -> VoiceController?,
) : BubbleOverlayHandle {
    constructor(context: Context) : this(
        context = context,
        bubbleProvider = { AppGraph.bubbleController },
        bubbleIfCreated = AppGraph::bubbleControllerIfCreated,
        voiceIfCreated = AppGraph::voiceControllerIfCreated,
    )
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val density = context.resources.displayMetrics.density

    private val bubbleOwner = OverlayOwner()
    private val outlineOwner = OverlayOwner()
    private var bubbleView: ComposeView? = null
    private var outlineView: ComposeView? = null
    private var outlinesJob: Job? = null

    private var on = false
    private var frontPkg: String? = null
    private var bubbleAdded = false
    private var outlineAdded = false

    private var centerX = 0
    private var centerY = 0
    private var positioned = false
    private var bubbleWidth = 0
    private var bubbleHeight = 0

    // The only way to close the bubble: drag it onto the ✕ that shows at the bottom while dragging.
    private val closeOwner = OverlayOwner()
    private var closeView: ComposeView? = null
    private var closeAdded = false
    private var dragging = false
    private val overClose = MutableStateFlow(false)

    private val bubbleParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val closeParams = WindowManager.LayoutParams(
        dp(CLOSE_WINDOW_DP),
        dp(CLOSE_WINDOW_DP),
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val outlineParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    ).apply {
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    override fun onAppOpened(currentFrontPackage: String?) {
        on = true
        if (currentFrontPackage != null) frontPkg = currentFrontPackage
        syncVisibility()
    }

    override fun onWindowStateChanged(pkg: String?) {
        if (pkg == null) return
        frontPkg = pkg
        syncVisibility()
    }

    override fun onHostResumed() {
        frontPkg = context.packageName
        syncVisibility()
    }

    fun hideByUser() {
        on = false
        positioned = false
        syncVisibility()
    }

    override fun destroy() {
        on = false
        syncVisibility()
        scope.cancel()
        bubbleOwner.destroy()
        outlineOwner.destroy()
        closeOwner.destroy()
        closeView?.disposeComposition()
        closeView = null
        bubbleView?.disposeComposition()
        outlineView?.disposeComposition()
        bubbleView = null
        outlineView = null
    }

    private fun shouldShow(): Boolean {
        val pkg = frontPkg ?: return false
        return on && pkg != context.packageName && !ScreenOutline.denied(pkg)
    }

    private fun syncVisibility() {
        if (shouldShow()) showBubble() else hideBubble()
    }

    private fun showBubble() {
        val controller = bubbleProvider()
        if (!positioned) resetPosition()
        if (!bubbleAdded) {
            val view = bubbleView ?: createBubbleView(controller).also { bubbleView = it }
            bubbleOwner.resume()
            try {
                windowManager.addView(view, bubbleParams)
                bubbleAdded = true
            } catch (_: WindowManager.BadTokenException) {
            } catch (_: IllegalStateException) {
            }
        }
        if (outlinesJob?.isActive != true) {
            outlinesJob = scope.launch {
                controller.outlines.collect { list ->
                    if (list.isNotEmpty() && bubbleAdded) showOutlines(controller) else hideOutlines()
                }
            }
        }
    }

    private fun hideBubble() {
        endDrag()
        outlinesJob?.cancel()
        outlinesJob = null
        hideOutlines()
        if (bubbleAdded) {
            bubbleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            bubbleOwner.pause()
            bubbleAdded = false
        }
        bubbleIfCreated()?.detach()
    }

    private fun showOutlines(controller: BubbleController) {
        if (outlineAdded) return
        val view = outlineView ?: createOutlineView(controller).also { outlineView = it }
        outlineOwner.resume()
        try {
            windowManager.addView(view, outlineParams)
            outlineAdded = true
        } catch (_: WindowManager.BadTokenException) {
        } catch (_: IllegalStateException) {
        }
    }

    private fun hideOutlines() {
        if (!outlineAdded) return
        outlineView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        outlineOwner.pause()
        outlineAdded = false
    }

    private fun createBubbleView(controller: BubbleController): ComposeView = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setViewTreeLifecycleOwner(bubbleOwner)
        setViewTreeSavedStateRegistryOwner(bubbleOwner)
        setContent {
            val look by controller.look.collectAsState()
            val v = voiceIfCreated()
            val zeroLevel = remember { MutableStateFlow(0f) }
            val inputLevel = v?.level ?: zeroLevel
            val outputLevel = v?.outputLevel ?: zeroLevel
            Box(
                Modifier.onSizeChanged { size ->
                    bubbleWidth = size.width
                    bubbleHeight = size.height
                    updateWindowPosition(size.width, size.height)
                },
            ) {
                BubbleContent(
                    look = look,
                    inputLevel = inputLevel,
                    outputLevel = outputLevel,
                    onTap = controller::onBubbleTap,
                    onDrag = ::onDrag,
                    onDragEnd = ::onDragEnd,
                    onClose = ::hideByUser,
                    onApprove = controller::approve,
                    onCancel = controller::cancel,
                )
            }
        }
    }

    private fun createOutlineView(controller: BubbleController): ComposeView = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setViewTreeLifecycleOwner(outlineOwner)
        setViewTreeSavedStateRegistryOwner(outlineOwner)
        setContent {
            val outlines by controller.outlines.collectAsState()
            OutlineLayer(outlines)
        }
    }

    private fun screenBounds(): Rect = windowManager.currentWindowMetrics.bounds

    private fun resetPosition() {
        val bounds = screenBounds()
        val idleSize = dp(56)
        val margin = dp(8)
        centerX = bounds.width() - margin - idleSize / 2
        centerY = (bounds.height() * 0.62f).roundToInt() + idleSize / 2
        bubbleParams.x = (centerX - idleSize / 2).coerceAtLeast(0)
        bubbleParams.y = (centerY - idleSize / 2).coerceAtLeast(0)
        positioned = true
    }

    private fun updateWindowPosition(w: Int = bubbleWidth, h: Int = bubbleHeight) {
        if (!bubbleAdded || w <= 0 || h <= 0) return
        val bounds = screenBounds()
        val maxX = (bounds.width() - w).coerceAtLeast(0)
        val maxY = (bounds.height() - h).coerceAtLeast(0)
        bubbleParams.x = (centerX - w / 2f).roundToInt().coerceIn(0, maxX)
        bubbleParams.y = (centerY - h / 2f).roundToInt().coerceIn(0, maxY)
        try {
            windowManager.updateViewLayout(bubbleView, bubbleParams)
        } catch (_: IllegalArgumentException) {
        }
    }

    private fun onDrag(dx: Float, dy: Float) {
        val bounds = screenBounds()
        val halfW = (bubbleWidth / 2f).roundToInt()
        val halfH = (bubbleHeight / 2f).roundToInt()
        centerX = (centerX + dx.roundToInt()).coerceIn(halfW, (bounds.width() - halfW).coerceAtLeast(halfW))
        centerY = (centerY + dy.roundToInt()).coerceIn(halfH, (bounds.height() - halfH).coerceAtLeast(halfH))
        updateWindowPosition()
        if (!dragging) {
            dragging = true
            showClose()
        }
        overClose.value = isOverClose()
    }

    private fun onDragEnd() {
        val close = dragging && overClose.value
        endDrag()
        if (close) hideByUser()
    }

    private fun endDrag() {
        dragging = false
        overClose.value = false
        if (closeAdded) {
            closeView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            closeOwner.pause()
            closeAdded = false
        }
    }

    private fun closeCenter(): Pair<Int, Int> {
        val bounds = screenBounds()
        return bounds.width() / 2 to bounds.height() - dp(CLOSE_FROM_BOTTOM_DP)
    }

    private fun isOverClose(): Boolean {
        val (x, y) = closeCenter()
        val dx = (centerX - x).toFloat()
        val dy = (centerY - y).toFloat()
        val reach = dp(CLOSE_REACH_DP).toFloat()
        return dx * dx + dy * dy <= reach * reach
    }

    private fun showClose() {
        if (closeAdded) return
        val view = closeView ?: ComposeView(context).apply {
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
            setViewTreeLifecycleOwner(closeOwner)
            setViewTreeSavedStateRegistryOwner(closeOwner)
            setContent { CloseTarget(overClose) }
        }.also { closeView = it }
        val (x, y) = closeCenter()
        closeParams.x = x - closeParams.width / 2
        closeParams.y = y - closeParams.height / 2
        closeOwner.resume()
        try {
            windowManager.addView(view, closeParams)
            closeAdded = true
        } catch (_: WindowManager.BadTokenException) {
        } catch (_: IllegalStateException) {
        }
    }

    private fun dp(v: Int): Int = (v * density).roundToInt()

    private class OverlayOwner : LifecycleOwner, SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val savedState = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

        init {
            savedState.performRestore(null)
            registry.currentState = Lifecycle.State.CREATED
        }

        fun resume() {
            if (registry.currentState != Lifecycle.State.DESTROYED) {
                registry.currentState = Lifecycle.State.RESUMED
            }
        }

        fun pause() {
            if (registry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                registry.currentState = Lifecycle.State.CREATED
            }
        }

        fun destroy() {
            if (registry.currentState != Lifecycle.State.DESTROYED) {
                registry.currentState = Lifecycle.State.DESTROYED
            }
        }
    }
}

@Composable
private fun OutlineLayer(outlines: List<Outline>) {
    val view = LocalView.current
    Canvas(Modifier.fillMaxSize()) {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val strokePx = 2.dp.toPx()
        val haloPx = 5.dp.toPx()
        val maxRadius = 16.dp.toPx()
        for (item in outlines) {
            val left = (item.rect.left - loc[0]).toFloat()
            val top = (item.rect.top - loc[1]).toFloat()
            val w = (item.rect.right - item.rect.left).toFloat()
            val h = (item.rect.bottom - item.rect.top).toFloat()
            if (w <= 0f || h <= 0f) continue
            val r = minOf(maxRadius, minOf(w, h) / 2f)
            if (item.strong) {
                drawRoundRect(
                    color = NovaColors.accent.copy(alpha = 0.25f),
                    topLeft = Offset(left - 2.dp.toPx(), top - 2.dp.toPx()),
                    size = Size(w + 4.dp.toPx(), h + 4.dp.toPx()),
                    cornerRadius = CornerRadius(r + 2.dp.toPx(), r + 2.dp.toPx()),
                    style = Stroke(width = haloPx),
                )
            }
            drawRoundRect(
                color = if (item.strong) NovaColors.accent else NovaColors.accent.copy(alpha = 0.6f),
                topLeft = Offset(left, top),
                size = Size(w, h),
                cornerRadius = CornerRadius(r, r),
                style = Stroke(width = strokePx),
            )
        }
    }
}

@Composable
private fun BubbleContent(
    look: BubbleLook,
    inputLevel: StateFlow<Float>,
    outputLevel: StateFlow<Float>,
    onTap: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onClose: () -> Unit,
    onApprove: () -> Unit,
    onCancel: () -> Unit,
) {
    if (look == BubbleLook.Approval) {
        ApprovalCapsule(
            onApprove = onApprove,
            onCancel = onCancel,
        )
        return
    }

    val description = when (look) {
        BubbleLook.Idle -> "NovaAgent voice assistant"
        BubbleLook.Listening -> "Listening, tap to stop"
        BubbleLook.Working -> "Working, tap to stop"
        BubbleLook.Speaking -> "NovaAgent speaking, tap to interrupt"
        BubbleLook.Done -> "Done"
        BubbleLook.Failed -> "Could not complete"
        BubbleLook.Approval -> "Confirm action"
    }

    Box(
        Modifier
            .semantics {
                contentDescription = description
                role = Role.Button
                onClick {
                    onTap()
                    true
                }
                // Screen reader users can't drag to the ✕.
                customActions = listOf(CustomAccessibilityAction("Close bubble") { onClose(); true })
            }
            .bubbleGestures(onTap = onTap, onDrag = onDrag, onDragEnd = onDragEnd),
        contentAlignment = Alignment.Center,
    ) {
        when (look) {
            BubbleLook.Idle -> IdleBubble()
            BubbleLook.Listening -> ListeningBubble(inputLevel)
            BubbleLook.Working -> WorkingBubble()
            BubbleLook.Speaking -> SpeakingBubble(outputLevel)
            BubbleLook.Done -> DoneBubble()
            BubbleLook.Failed -> FailedBubble()
            BubbleLook.Approval -> Unit
        }
    }
}

@Composable
private fun IdleBubble() {
    Box(
        Modifier
            .size(56.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer)
            .padding(6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(R.drawable.nova_logo),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().clip(CircleShape),
        )
    }
}

private val LISTENING_WEIGHTS = floatArrayOf(0.42f, 0.72f, 1.0f, 0.72f, 0.42f)

@Composable
private fun ListeningBubble(levelFlow: StateFlow<Float>) {
    val normAnim = remember { Animatable(0.18f) }
    LaunchedEffect(levelFlow) {
        levelFlow.collectLatest { level ->
            normAnim.animateTo((level * 5f).coerceIn(0.18f, 1f), tween(durationMillis = 80))
        }
    }
    Box(
        Modifier
            .size(88.dp)
            .clip(CircleShape)
            .background(NovaColors.accent.copy(alpha = 0.25f)),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(72.dp)
                .shadow(8.dp, CircleShape)
                .clip(CircleShape)
                .background(NovaColors.primary),
            contentAlignment = Alignment.Center,
        ) {
            val norm = normAnim.value
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (w in LISTENING_WEIGHTS) {
                    val barH = (10f + 22f * norm * w).dp
                    Box(
                        Modifier
                            .width(4.dp)
                            .height(barH)
                            .clip(CircleShape)
                            .background(NovaColors.onPrimary),
                    )
                }
            }
        }
    }
}

@Composable
private fun WorkingBubble() {
    val transition = rememberInfiniteTransition(label = "bubble-working")
    val angle by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(durationMillis = 900, easing = LinearEasing)),
        label = "bubble-spin",
    )
    Box(
        Modifier
            .size(64.dp)
            .shadow(8.dp, CircleShape)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 3.dp.toPx()
            val inset = stroke / 2f + 1.5.dp.toPx()
            val arcSize = Size(size.width - inset * 2, size.height - inset * 2)
            drawArc(
                color = NovaColors.surfaceContainerHigh,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke),
            )
            rotate(angle) {
                drawArc(
                    color = NovaColors.accent,
                    startAngle = -90f,
                    sweepAngle = 260f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Icon(
            GlassIcons.Stop,
            contentDescription = null,
            tint = NovaColors.onPrimary,
            modifier = Modifier.size(22.dp),
        )
    }
}

@Composable
private fun SpeakingBubble(outputLevelFlow: StateFlow<Float>) {
    val levelAnim = remember { Animatable(0.35f) }
    LaunchedEffect(outputLevelFlow) {
        outputLevelFlow.collectLatest { level ->
            levelAnim.animateTo((0.35f + level * 2.5f).coerceIn(0.35f, 1f), tween(durationMillis = 90))
        }
    }
    val transition = rememberInfiniteTransition(label = "bubble-speaking")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2f * PI).toFloat(),
        animationSpec = infiniteRepeatable(tween(durationMillis = 1200, easing = LinearEasing), RepeatMode.Restart),
        label = "bubble-wave-phase",
    )
    Box(
        Modifier
            .size(96.dp)
            .clip(CircleShape)
            .border(1.dp, NovaColors.accent.copy(alpha = 0.30f), CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(84.dp)
                .clip(CircleShape)
                .border(1.dp, NovaColors.accent.copy(alpha = 0.65f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(72.dp)
                    .shadow(8.dp, CircleShape)
                    .clip(CircleShape)
                    .background(NovaColors.surfaceContainer),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(Modifier.size(width = 36.dp, height = 24.dp)) {
                    val midY = size.height / 2f
                    val amp = (size.height * 0.38f) * levelAnim.value
                    val path = Path()
                    val steps = 24
                    for (i in 0..steps) {
                        val t = i.toFloat() / steps
                        val envelope = sin(t * PI).toFloat()
                        val y = midY + sin(t * 3f * PI.toFloat() - phase) * amp * envelope
                        val x = t * size.width
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    drawPath(
                        path = path,
                        color = NovaColors.accent,
                        style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round),
                    )
                }
            }
        }
    }
}

@Composable
private fun DoneBubble() {
    Box(
        Modifier
            .size(64.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 3.dp.toPx()
            val inset = stroke / 2f + 1.5.dp.toPx()
            drawArc(
                color = NovaColors.accent,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - inset * 2, size.height - inset * 2),
                style = Stroke(width = stroke),
            )
        }
        Icon(
            GlassIcons.Check,
            contentDescription = null,
            tint = NovaColors.accent,
            modifier = Modifier.size(26.dp),
        )
    }
}

@Composable
private fun FailedBubble() {
    Box(
        Modifier
            .size(64.dp)
            .shadow(6.dp, CircleShape)
            .clip(CircleShape)
            .background(NovaColors.surfaceContainer),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val stroke = 3.dp.toPx()
            val inset = stroke / 2f + 1.5.dp.toPx()
            drawArc(
                color = NovaColors.outline,
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - inset * 2, size.height - inset * 2),
                style = Stroke(
                    width = stroke,
                    cap = StrokeCap.Round,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12.dp.toPx(), 7.dp.toPx()), 0f),
                ),
            )
        }
        Icon(
            GlassIcons.QuestionMark,
            contentDescription = null,
            tint = NovaColors.onPrimary,
            modifier = Modifier.size(26.dp),
        )
    }
}

@Composable
private fun ApprovalCapsule(
    onApprove: () -> Unit,
    onCancel: () -> Unit,
) {
    Column(
        Modifier
            .shadow(8.dp, RoundedCornerShape(50))
            .clip(RoundedCornerShape(50))
            .background(NovaColors.surfaceContainer)
            .padding(8.dp)
            .semantics { contentDescription = "Confirm action" },
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(NovaColors.primary)
                .clickable(role = Role.Button, onClick = onApprove)
                .semantics { contentDescription = "Approve" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Check,
                contentDescription = null,
                tint = NovaColors.onPrimary,
                modifier = Modifier.size(26.dp),
            )
        }
        Box(
            Modifier
                .size(56.dp)
                .clip(CircleShape)
                .background(NovaColors.surfaceContainerHigh)
                .clickable(role = Role.Button, onClick = onCancel)
                .semantics { contentDescription = "Cancel" },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                GlassIcons.Close,
                contentDescription = null,
                tint = NovaColors.onPrimary,
                modifier = Modifier.size(26.dp),
            )
        }
    }
}

/** Tap and drag. Raw screen coordinates, because the window moves under the finger while dragging. */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun Modifier.bubbleGestures(
    onTap: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
): Modifier {
    val context = LocalContext.current
    val tap by rememberUpdatedState(onTap)
    val dragEnd by rememberUpdatedState(onDragEnd)
    val drag by rememberUpdatedState(onDrag)
    val detector = remember {
        GestureDetector(
            context,
            object : GestureDetector.SimpleOnGestureListener() {
                private var lastX = 0f
                private var lastY = 0f

                override fun onDown(e: MotionEvent): Boolean {
                    lastX = e.rawX
                    lastY = e.rawY
                    return true
                }

                override fun onSingleTapUp(e: MotionEvent): Boolean {
                    tap()
                    return true
                }

                override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
                    drag(e2.rawX - lastX, e2.rawY - lastY)
                    lastX = e2.rawX
                    lastY = e2.rawY
                    return true
                }
            },
        ).apply { setIsLongpressEnabled(false) } // a long press would stop the drag
    }
    return pointerInteropFilter { event ->
        detector.onTouchEvent(event).also {
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) dragEnd()
        }
    }
}

private const val CLOSE_WINDOW_DP = 80
private const val CLOSE_FROM_BOTTOM_DP = 140
private const val CLOSE_REACH_DP = 72

/** The ✕ the bubble is dropped on to close it; bigger and red while the bubble is over it. */
@Composable
private fun CloseTarget(over: StateFlow<Boolean>) {
    val isOver by over.collectAsState()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .size(if (isOver) 72.dp else 56.dp)
                .shadow(8.dp, CircleShape)
                .clip(CircleShape)
                .background(if (isOver) CLOSE_RED else NovaColors.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Icon(GlassIcons.Close, contentDescription = null, tint = NovaColors.onPrimary, modifier = Modifier.size(28.dp))
        }
    }
}

private val CLOSE_RED = androidx.compose.ui.graphics.Color(0xFFD93025)
