package dev.draco.launcher.agent

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import dev.draco.launcher.agent.tools.OutlineLine
import dev.draco.launcher.agent.tools.ScreenControl
import dev.draco.launcher.agent.tools.ScreenNode
import dev.draco.launcher.agent.tools.ScreenOutline
import dev.draco.launcher.agent.tools.ScreenReading

/**
 * Lets the phone brain read the screen and tap, type and scroll, only when the user turned this service on in
 * Settings → Accessibility. It never acts on its own: every call comes from a tool the user approved.
 * Password fields and the apps in [ScreenOutline.DENIED_PACKAGES] are never read or typed into.
 */
class DracoAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        Bridge.service = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (Bridge.service === this) Bridge.service = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /** The tools' view of this service ([enabled] is false until the user switches it on). */
    object Bridge : ScreenControl {
        @Volatile var service: DracoAccessibilityService? = null
        @Volatile private var lines: List<OutlineLine> = emptyList()

        override fun enabled() = service != null

        override fun read(maxLines: Int): ScreenReading {
            val s = service ?: return ScreenReading.Empty
            val root = s.rootInActiveWindow ?: return ScreenReading.Empty
            val reading = ScreenOutline.build(root.packageName?.toString().orEmpty(), toNode(root, 0, intArrayOf(0)), maxLines)
            lines = (reading as? ScreenReading.Outline)?.lines.orEmpty()
            return reading
        }

        override fun tap(id: Int): Boolean {
            var n = (lines.firstOrNull { it.id == id }?.node?.ref as? AccessibilityNodeInfo) ?: return false
            // The labelled text is often inside the clickable row: climb to the nearest tappable parent.
            while (!n.isClickable) n = n.parent ?: return false
            return n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        }

        override fun type(id: Int, text: String): Boolean {
            val line = lines.firstOrNull { it.id == id } ?: return false
            if (line.node.password || !line.node.editable) return false
            val n = line.node.ref as? AccessibilityNodeInfo ?: return false
            val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }

        override fun scroll(forward: Boolean): Boolean {
            val root = service?.rootInActiveWindow ?: return false
            val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            // An outer scroll area often only hides the header: the biggest innermost list is the content.
            return innerScrollables(root).sortedByDescending(::area).any { it.performAction(action) }
        }

        override fun press(button: String): Boolean = service?.performGlobalAction(
            if (button == "home") GLOBAL_ACTION_HOME else GLOBAL_ACTION_BACK,
        ) ?: false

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
            return ScreenNode(
                text = n.text?.toString(), desc = n.contentDescription?.toString(), clickable = n.isClickable,
                editable = n.isEditable, scrollable = n.isScrollable, password = n.isPassword, children = kids, ref = n,
                checked = if (n.isCheckable) n.isChecked else null, hint = n.hintText?.toString(),
                moreAbove = if (n.isScrollable) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD in n.actionList else null,
                moreBelow = if (n.isScrollable) AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD in n.actionList else null,
            )
        }

        private const val MAX_DEPTH = 30
        private const val MAX_NODES = 400
    }
}
