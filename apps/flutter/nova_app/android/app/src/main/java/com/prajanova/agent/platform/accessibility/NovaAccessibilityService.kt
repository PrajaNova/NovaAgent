package com.prajanova.agent.platform.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.host.phone.ScreenRect
import com.prajanova.agent.platform.bubble.BubbleOverlayHandle

/**
 * Lets the phone brain read the screen and tap, type and scroll, only when the user turned this service on in
 * Settings → Accessibility. It never acts on its own: every call comes from a tool the user approved.
 * Password fields and the apps in [ScreenReader.DENIED_PACKAGES] are never read or typed into.
 */
class NovaAccessibilityService : AccessibilityService() {
    private var overlay: BubbleOverlayHandle? = null

    override fun onServiceConnected() {
        Bridge.service = this
        overlay?.destroy()
        overlay = AppGraph.attachBubbleOverlay(this)
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        overlay?.destroy()
        overlay = null
        if (Bridge.service === this) Bridge.service = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        overlay?.destroy()
        overlay = null
        if (Bridge.service === this) Bridge.service = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        overlay?.onWindowStateChanged(frontPackage(event))
    }

    override fun onInterrupt() = Unit

    internal fun frontPackage(event: AccessibilityEvent?): String? {
        val winList = windows
        if (event != null && isOverlayOrImeEvent(event, winList)) return null
        val activePkg = rootInActiveWindow?.packageName?.toString()
        if (activePkg != null && ScreenReader.denied(activePkg)) return activePkg
        val topAppPkg = winList
            ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            ?.maxByOrNull { it.layer }
            ?.root?.packageName?.toString()
        return topAppPkg ?: activePkg?.takeIf { it != packageName } ?: event?.packageName?.toString()
    }

    private fun isOverlayOrImeEvent(event: AccessibilityEvent, winList: List<AccessibilityWindowInfo>?): Boolean {
        if (winList == null) return false
        val winType = winList.firstOrNull { it.id == event.windowId }?.type
        if (winType == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
            winType == AccessibilityWindowInfo.TYPE_INPUT_METHOD
        ) {
            return true
        }
        val evPkg = event.packageName?.toString() ?: return false
        return winList.any {
            it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD && it.root?.packageName?.toString() == evPkg
        }
    }

    /** The tools' view of this service ([enabled] is false until the user switches it on). */
    object Bridge : ScreenControl {
        @Volatile var service: NovaAccessibilityService? = null
        @Volatile private var lines: List<OutlineLine> = emptyList()
        private val mainHandler = Handler(Looper.getMainLooper())

        override fun enabled() = service != null

        override fun read(maxLines: Int): ScreenReading {
            val s = service ?: return ScreenReading.Empty
            val root = appRoot(s) ?: return ScreenReading.Empty
            val pkg = root.packageName?.toString().orEmpty()
            val reading = ScreenReader.build(
                pkg,
                toNode(root, 0, intArrayOf(0)),
                maxLines,
                density = s.resources.displayMetrics.density,
                app = AppScreens.forPkg(pkg),
            )
            lines = (reading as? ScreenReading.Outline)?.lines.orEmpty()
            return reading
        }

        override fun tap(id: Int): Boolean {
            var n = (lines.firstOrNull { it.id == id }?.node?.ref as? AccessibilityNodeInfo) ?: return false
            // The labelled text is often inside the clickable row: climb to the nearest tappable parent.
            while (!n.isClickable) n = n.parent ?: return false
            if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
            val s = service ?: return false
            val r = Rect().also(n::getBoundsInScreen)
            val cx = r.exactCenterX()
            val cy = r.exactCenterY()
            if (r.isEmpty || cx < 0f || cy < 0f) return false
            val stroke = GestureDescription.StrokeDescription(Path().apply { moveTo(cx, cy) }, 0L, 50L)
            return s.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
        }

        override fun type(id: Int, text: String): Boolean {
            val line = lines.firstOrNull { it.id == id } ?: return false
            if (line.node.password || !line.node.editable) return false
            val n = line.node.ref as? AccessibilityNodeInfo ?: return false
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        override fun submit(id: Int): Boolean {
            val line = lines.firstOrNull { it.id == id } ?: return false
            if (line.node.password || !line.node.editable) return false
            val n = line.node.ref as? AccessibilityNodeInfo ?: return false
            return n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }

        override fun bounds(id: Int): ScreenRect? {
            val n = (lines.firstOrNull { it.id == id }?.node?.ref as? AccessibilityNodeInfo) ?: return null
            val r = Rect().also(n::getBoundsInScreen)
            return ScreenRect(r.left, r.top, r.right, r.bottom)
        }

        override fun scroll(forward: Boolean): Boolean {
            val s = service ?: return false
            val root = appRoot(s) ?: return false
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            // An outer scroll area often only hides the header: the biggest innermost list is the content.
            return innerScrollables(root).sortedByDescending(::area).any { it.performAction(action) }
        }

        override fun press(button: String): Boolean = service?.performGlobalAction(
            if (button == "home") GLOBAL_ACTION_HOME else GLOBAL_ACTION_BACK,
        ) ?: false

        override fun frontPackage(): String? = service?.frontPackage(null)

        override fun appOpened() {
            if (!AppGraph.voiceBubbleEnabled()) return
            mainHandler.post {
                val s = service ?: return@post
                s.overlay?.onAppOpened(s.frontPackage(null))
            }
        }

        /** Shows the bubble over the app in front, unless Settings "voice bubble" is off. */
        fun showBubble() {
            if (!AppGraph.voiceBubbleEnabled()) return
            val show = { service?.overlay?.onAppOpened(null); Unit }
            if (Looper.myLooper() == Looper.getMainLooper()) show() else mainHandler.post(show)
        }

        /** Settings "voice bubble" turned off: a fresh overlay starts with the bubble off, so it stays hidden. */
        fun bubbleTurnedOff() {
            val reset = {
                service?.let { s ->
                    s.overlay?.destroy()
                    s.overlay = AppGraph.attachBubbleOverlay(s, open = false)
                }
                Unit
            }
            if (Looper.myLooper() == Looper.getMainLooper()) reset() else mainHandler.post(reset)
        }

        fun showBubbleForWake() {
            val show = { service?.overlay?.showForWake(); Unit }
            if (Looper.myLooper() == Looper.getMainLooper()) show() else mainHandler.post(show)
        }

        fun hideBubble() {
            val hide = { service?.overlay?.onHostResumed(); Unit }
            if (Looper.myLooper() == Looper.getMainLooper()) hide() else mainHandler.post(hide)
        }

        /**
         * Avoids reading our own bubble overlay when another app is in front; returns NovaAgent's root
         * only when NovaAgent itself is the top application window.
         */
        private fun appRoot(s: NovaAccessibilityService): AccessibilityNodeInfo? {
            val myPkg = s.packageName
            val active = s.rootInActiveWindow
            if (active != null && active.packageName?.toString() != myPkg) return active
            return s.windows
                ?.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                ?.maxByOrNull { it.layer }
                ?.root
                ?: active
        }

        private fun innerScrollables(n: AccessibilityNodeInfo): List<AccessibilityNodeInfo> {
            val inside = (0 until n.childCount).mapNotNull { n.getChild(it) }.filter { it.isVisibleToUser }.flatMap(::innerScrollables)
            return if (inside.isEmpty() && n.isScrollable) listOf(n) else inside
        }

        private fun area(n: AccessibilityNodeInfo): Int = Rect().also(n::getBoundsInScreen).let { it.width() * it.height() }

        private fun toNode(n: AccessibilityNodeInfo, depth: Int, count: IntArray): ScreenNode {
            count[0]++
            val kids = if (depth >= MAX_DEPTH) emptyList() else (0 until n.childCount).mapNotNull { i ->
                if (count[0] >= MAX_NODES) null else n.getChild(i)?.takeIf { it.isVisibleToUser }?.let { toNode(it, depth + 1, count) }
            }
            val r = Rect().also(n::getBoundsInScreen)
            return ScreenNode(
                text = n.text?.toString(), desc = n.contentDescription?.toString(), clickable = n.isClickable,
                editable = n.isEditable, scrollable = n.isScrollable, password = n.isPassword, children = kids, ref = n,
                checked = if (n.isCheckable) n.isChecked else null, hint = n.hintText?.toString(),
                moreAbove = if (n.isScrollable) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD in n.actionList else null,
                moreBelow = if (n.isScrollable) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD in n.actionList else null,
                focused = n.isFocused,
                bounds = ScreenRect(r.left, r.top, r.right, r.bottom),
                viewId = n.viewIdResourceName,
            )
        }

        private const val MAX_DEPTH = 30
        private const val MAX_NODES = 400
    }
}
