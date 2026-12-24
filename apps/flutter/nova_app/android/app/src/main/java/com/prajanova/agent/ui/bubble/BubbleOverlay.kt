package com.prajanova.agent.ui.bubble

import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.MainActivity
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.platform.accessibility.ScreenTaskState
import com.prajanova.agent.platform.accessibility.ScreenTaskUi
import com.prajanova.agent.platform.bubble.BubbleCard
import com.prajanova.agent.platform.bubble.BubbleController
import com.prajanova.agent.platform.bubble.BubbleLook
import com.prajanova.agent.platform.bubble.BubbleOverlayHandle
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import com.prajanova.agent.voice.VoiceController
import com.prajanova.agent.voice.permissionClockMs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Hosts the draggable voice bubble `TYPE_ACCESSIBILITY_OVERLAY` window inside `NovaAccessibilityService`, the card
 * that rises above it (with a scrim behind confirm cards), the ✕ close target, and the screen-control bar and
 * hand-back card of a running screen task. Must only be called on the main thread.
 */
class BubbleOverlay(
    private val context: Context,
    private val bubbleProvider: () -> BubbleController,
    private val bubbleIfCreated: () -> BubbleController?,
    private val voiceIfCreated: () -> VoiceController?,
    private val onBubbleChanged: (Boolean) -> Unit = AppGraph::onBubbleChanged,
    private val screenTask: StateFlow<ScreenTaskUi?> = ScreenTaskState.ui,
    private val answerHandBack: (Boolean) -> Unit = ScreenTaskState::answer,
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
    private var bubbleView: ComposeView? = null

    private var on = false
    private var wakeShowing = false
    private var frontPkg: String? = null
    private var bubbleAdded = false
    /** Hidden (not removed) while the screen-control bar stands in for it, so its conversation goes on. */
    private var bubbleSuppressed = false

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

    // The card above the bubble, in its own window that follows the bubble.
    private val cardOwner = OverlayOwner()
    private var cardView: ComposeView? = null
    private var cardAdded = false
    private var cardWindowHeight = 0
    private val cardFlow = MutableStateFlow<BubbleCard?>(null)
    private var cardJob: Job? = null

    // Dims the other app behind a confirm card; never takes a touch.
    private var scrimView: View? = null
    private var scrimAdded = false

    // The screen-control bar, or the hand-back card, while a screen task drives another app.
    private val taskOwner = OverlayOwner()
    private var taskView: ComposeView? = null
    private var taskAdded = false
    private var taskUi: ScreenTaskUi? = null
    private val taskFlow = MutableStateFlow<ScreenTaskUi?>(null)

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

    private val cardParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.START
    }

    private val scrimParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
    )

    private val taskParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.END
    }

    init {
        scope.launch {
            screenTask.collect {
                taskUi = it
                taskFlow.value = it
                syncTask()
            }
        }
    }

    private fun setBubbleOn(value: Boolean) {
        if (on == value) return
        on = value
        onBubbleChanged(value)
    }

    override fun onAppOpened(currentFrontPackage: String?) {
        setBubbleOn(true)
        if (currentFrontPackage != null) frontPkg = currentFrontPackage
        syncVisibility()
        syncTask()
    }

    override fun onWindowStateChanged(pkg: String?) {
        if (pkg == null) return
        frontPkg = pkg
        syncVisibility()
        syncTask()
    }

    override fun onHostResumed() {
        wakeShowing = false
        frontPkg = context.packageName
        syncVisibility()
        syncTask()
    }

    @Suppress("DEPRECATION")
    override fun showForWake() {
        wakeShowing = true
        bubbleParams.flags = bubbleParams.flags or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
        setBubbleOn(true)
        showBubble()
        if (bubbleAdded) {
            bubbleView?.let { runCatching { windowManager.updateViewLayout(it, bubbleParams) } }
        }
    }

    fun hideByUser() {
        wakeShowing = false
        bubbleIfCreated()?.closeBubble()
        setBubbleOn(false)
        positioned = false
        syncVisibility()
    }

    override fun destroy() {
        wakeShowing = false
        setBubbleOn(false)
        syncVisibility()
        removeTask()
        scope.cancel()
        bubbleOwner.destroy()
        closeOwner.destroy()
        cardOwner.destroy()
        taskOwner.destroy()
        closeView?.disposeComposition()
        closeView = null
        cardView?.disposeComposition()
        cardView = null
        taskView?.disposeComposition()
        taskView = null
        bubbleView?.disposeComposition()
        bubbleView = null
    }

    private fun shouldShow(): Boolean {
        if (wakeShowing) return on
        return on && otherAppInFront()
    }

    private fun otherAppInFront(): Boolean {
        val pkg = frontPkg ?: return false
        return pkg != context.packageName && !ScreenReader.denied(pkg)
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
            if (bubbleAdded) {
                applySuppression()
                cardJob?.cancel()
                cardJob = scope.launch {
                    controller.card.collect {
                        cardFlow.value = it
                        syncTask() // a confirm card brings the bubble back from behind the bar
                    }
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun hideBubble() {
        endDrag()
        wakeShowing = false
        bubbleParams.flags = bubbleParams.flags and WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED.inv()
        cardJob?.cancel()
        cardJob = null
        cardFlow.value = null
        if (bubbleAdded) {
            bubbleView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            bubbleOwner.pause()
            bubbleAdded = false
        }
        syncCard()
        bubbleIfCreated()?.detach()
    }

    private fun reduceMotion(): Boolean =
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

    private fun overlayView(owner: OverlayOwner, content: @Composable () -> Unit): ComposeView = ComposeView(context).apply {
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
        setViewTreeLifecycleOwner(owner)
        setViewTreeSavedStateRegistryOwner(owner)
        val reduce = reduceMotion()
        setContent { CompositionLocalProvider(LocalReduceMotion provides reduce) { content() } }
    }

    private fun createBubbleView(controller: BubbleController): ComposeView = overlayView(bubbleOwner) {
        val look by controller.look.collectAsState()
        val v = voiceIfCreated()
        val zeroLevel = remember { MutableStateFlow(0f) }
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
                outputLevel = outputLevel,
                onTap = controller::onBubbleTap,
                onStop = controller::stop,
                onDrag = ::onDrag,
                onDragEnd = ::onDragEnd,
                onClose = ::hideByUser,
            )
        }
    }

    // ---- The card above the bubble ----

    private fun syncCard() {
        val card = cardFlow.value
        // While a screen task runs, only a confirm card (a risky tap it asks about) rises above the bubble.
        val want = card != null && bubbleAdded && !bubbleSuppressed && (taskUi == null || card is BubbleCard.Confirm)
        val wantScrim = want && card is BubbleCard.Confirm
        if (wantScrim && !scrimAdded) {
            val scrim = scrimView ?: View(context).apply { setBackgroundColor(SCRIM_ARGB) }.also { scrimView = it }
            if (runCatching { windowManager.addView(scrim, scrimParams) }.isSuccess) {
                scrimAdded = true
                // Windows of one type stack in the order they are added: put the bubble and its card back on top.
                restack(bubbleView, bubbleParams, bubbleAdded)
                restack(cardView, cardParams, cardAdded)
            }
        } else if (!wantScrim && scrimAdded) {
            scrimView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            scrimAdded = false
        }
        if (want && !cardAdded) {
            val view = cardView ?: overlayView(cardOwner) { CardWindow() }.also { cardView = it }
            positionCard()
            cardOwner.resume()
            cardAdded = runCatching { windowManager.addView(view, cardParams) }.isSuccess
        } else if (!want && cardAdded) {
            cardView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            cardOwner.pause()
            cardAdded = false
            cardWindowHeight = 0
        }
    }

    private fun restack(view: View?, params: WindowManager.LayoutParams, added: Boolean) {
        if (view == null || !added) return
        runCatching {
            windowManager.removeViewImmediate(view)
            windowManager.addView(view, params)
        }
    }

    @Composable
    private fun CardWindow() {
        val card by cardFlow.collectAsState()
        val c = card ?: return
        val controller = bubbleIfCreated() ?: return
        val actions = remember(controller) {
            BubbleCardActions(
                onNo = controller::cancel,
                onOnce = {
                    val shown = (cardFlow.value as? BubbleCard.Confirm)?.shownAtMs ?: 0L
                    if (permissionClockMs() - shown >= PERMISSION_ARM_MS) controller.approve()
                },
                onAlways = controller::approveAlways,
                onOpenChat = ::openChat,
                onUndo = { controller.undo() },
            )
        }
        Box(
            Modifier
                .padding(CARD_SHADOW_PAD)
                .onSizeChanged {
                    cardWindowHeight = it.height + 2 * dp(CARD_SHADOW_PAD.value.roundToInt())
                    positionCard()
                },
        ) {
            BubbleCardView(c, actions, Modifier.fillMaxWidth())
        }
    }

    private fun openChat() {
        runCatching {
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    /**
     * The card's right edge is 4 dp right of the bubble's (left edges when the bubble is on the left half), its
     * bottom 20 dp above the bubble's top, or below the bubble when there is no room; 16 dp from every edge.
     */
    private fun positionCard() {
        val b = screenBounds()
        val pad = dp(CARD_SHADOW_PAD.value.roundToInt())
        val margin = dp(16)
        val half = dp(BUBBLE_SIZE.value.roundToInt()) / 2
        val cw = min(b.width() - 2 * margin, dp(CARD_MAX_WIDTH_DP))
        val ch = (cardWindowHeight - 2 * pad).coerceAtLeast(0)
        val left = if (centerX >= b.width() / 2) centerX + half + dp(4) - cw else centerX - half - dp(4)
        val x = left.coerceIn(margin, (b.width() - margin - cw).coerceAtLeast(margin))
        var top = centerY - half - dp(20) - ch
        if (top < margin) top = centerY + half + dp(20)
        top = top.coerceIn(margin, (b.height() - margin - ch).coerceAtLeast(margin))
        cardParams.width = cw + 2 * pad
        cardParams.x = x - pad
        cardParams.y = top - pad
        if (cardAdded) runCatching { windowManager.updateViewLayout(cardView, cardParams) }
    }

    // ---- Screen-control bar and hand-back card ----

    private fun syncTask() {
        val ui = taskUi?.takeIf { otherAppInFront() }
        if (ui != null && !taskAdded) {
            val view = taskView ?: overlayView(taskOwner) { TaskWindow() }.also { taskView = it }
            positionTask(ui)
            taskOwner.resume()
            taskAdded = runCatching { windowManager.addView(view, taskParams) }.isSuccess
        } else if (ui != null) {
            positionTask(ui)
        } else {
            removeTask()
        }
        // The bar stands in for the bubble, except for a confirm card; the hand-back card shows with it.
        val suppress = ui != null && ui.handBack == null && cardFlow.value !is BubbleCard.Confirm
        if (suppress != bubbleSuppressed) {
            bubbleSuppressed = suppress
            applySuppression()
        }
        syncCard()
    }

    private fun removeTask() {
        if (taskAdded) {
            taskView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            taskOwner.pause()
            taskAdded = false
        }
        if (bubbleSuppressed) {
            bubbleSuppressed = false
            applySuppression()
        }
    }

    private fun applySuppression() {
        val view = bubbleView ?: return
        view.visibility = if (bubbleSuppressed) View.INVISIBLE else View.VISIBLE
        bubbleParams.flags = if (bubbleSuppressed) {
            bubbleParams.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            bubbleParams.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (bubbleAdded) runCatching { windowManager.updateViewLayout(view, bubbleParams) }
    }

    /** Bar: 16 dp from the sides, 24 dp from the bottom. Hand-back card: 16 dp from the right, 116 dp from the bottom. */
    private fun positionTask(ui: ScreenTaskUi) {
        val b = screenBounds()
        val pad = dp(CARD_SHADOW_PAD.value.roundToInt())
        val margin = dp(16)
        val maxW = if (ui.handBack != null) CARD_MAX_WIDTH_DP else TASK_BAR_MAX_WIDTH_DP
        taskParams.width = min(b.width() - 2 * margin, dp(maxW)) + 2 * pad
        taskParams.x = margin - pad
        taskParams.y = dp(if (ui.handBack != null) 116 else 24) - pad
        if (taskAdded) runCatching { windowManager.updateViewLayout(taskView, taskParams) }
    }

    @Composable
    private fun TaskWindow() {
        val task by taskFlow.collectAsState()
        val ui = task ?: return
        Box(Modifier.padding(CARD_SHADOW_PAD)) {
            val reason = ui.handBack
            if (reason != null) {
                HandBackView(reason, onStop = ::stopTask, onContinue = { answerHandBack(true) }, modifier = Modifier.fillMaxWidth())
            } else {
                TaskBarView(ui, onStop = ::stopTask, modifier = Modifier.fillMaxWidth())
            }
        }
    }

    /** Stop and Stop task: end a hand-back wait, then cancel the turn the way the bubble's Stop does. */
    private fun stopTask() {
        answerHandBack(false)
        bubbleProvider().stop()
    }

    // ---- Position and drag ----

    private fun screenBounds(): Rect = windowManager.currentWindowMetrics.bounds

    private fun resetPosition() {
        val bounds = screenBounds()
        val half = dp(BUBBLE_SIZE.value.roundToInt()) / 2
        val window = 2 * half + 2 * dp(BUBBLE_SHADOW_PAD.value.roundToInt())
        if (USE_PROPOSED_DEFAULT_SPOT) {
            centerX = bounds.width() - dp(20) - half
            centerY = bounds.height() - dp(32) - half
        } else {
            centerX = bounds.width() - dp(8) - half
            centerY = (bounds.height() * 0.62f).roundToInt() + half
        }
        bubbleParams.x = (centerX - window / 2).coerceAtLeast(0)
        bubbleParams.y = (centerY - window / 2).coerceAtLeast(0)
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
        if (cardAdded) positionCard()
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
private fun BubbleContent(
    look: BubbleLook,
    outputLevel: StateFlow<Float>,
    onTap: () -> Unit,
    onStop: () -> Unit,
    onDrag: (Float, Float) -> Unit,
    onDragEnd: () -> Unit,
    onClose: () -> Unit,
) {
    val description = when (look) {
        BubbleLook.Idle, BubbleLook.Done, BubbleLook.Failed -> "NovaAgent voice bubble"
        BubbleLook.Listening -> "Listening, tap to stop"
        BubbleLook.Working -> "Working"
        BubbleLook.Speaking -> "Speaking, tap to stop"
        BubbleLook.Approval -> "NovaAgent is listening"
    }
    val level by outputLevel.collectAsState()
    Box(Modifier.padding(BUBBLE_SHADOW_PAD)) {
        BubbleButton(
            look = look,
            outputLevel = if (look == BubbleLook.Speaking) level else 0f,
            modifier = Modifier
                .semantics {
                    contentDescription = description
                    if (look != BubbleLook.Approval) {
                        role = Role.Button
                        onClick {
                            onTap()
                            true
                        }
                    }
                    // Screen reader users can't drag to the ✕.
                    customActions = listOfNotNull(
                        CustomAccessibilityAction("Stop") { onStop(); true }.takeIf { look == BubbleLook.Working },
                        CustomAccessibilityAction("Close bubble") { onClose(); true },
                    )
                }
                .bubbleGestures(onTap = onTap, onDrag = onDrag, onDragEnd = onDragEnd),
        )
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

private const val CLOSE_WINDOW_DP = 112
private const val CLOSE_FROM_BOTTOM_DP = 140
private const val CLOSE_REACH_DP = 72

/** The ✕ the bubble is dropped on to close it; bigger and red while the bubble is over it. */
@Composable
private fun CloseTarget(over: StateFlow<Boolean>) {
    val isOver by over.collectAsState()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CloseTargetView(isOver) }
}

/** The confirm-card scrim, `rgba(15,23,42,0.18)`. */
private val SCRIM_ARGB = android.graphics.Color.argb(46, 15, 23, 42)

/**
 * Where the bubble first appears. Today: 8 dp from the right edge, its top at 62% of the height. BUBBLE.md proposes
 * 20 dp from the right and 32 dp from the bottom.
 * TODO(owner): approve the new spot, then set this to true.
 */
const val USE_PROPOSED_DEFAULT_SPOT = false

/**
 * BUBBLE.md proposes an ink "Tap to talk" tip left of the idle bubble, the first time it shows in a process, hidden
 * after the first tap or 5 s. Not built: the bubble shows no tip today.
 * TODO(owner): approve the tip, then build it (BUBBLE.md, "Tap to talk" tip) and set this to true.
 */
const val SHOW_TAP_TO_TALK_TIP = false
