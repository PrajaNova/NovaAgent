package com.prajanova.agent.host.phone

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/** Settings → Accessibility is a Settings page, not a runtime dialog; never asked automatically. */
const val ACCESSIBILITY_PERMISSION = "com.prajanova.agent.permission.ACCESSIBILITY"

/** One node of the screen as the reader sees it. [ref] is whatever lets the service act on it later. */
class ScreenNode(
    val text: String? = null,
    val desc: String? = null,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val password: Boolean = false,
    /** On or off for a switch or checkbox; null for anything else. */
    val checked: Boolean? = null,
    val hint: String? = null,
    /** A scroll area has more content that way; null when unknown. */
    val moreAbove: Boolean? = null,
    val moreBelow: Boolean? = null,
    val children: List<ScreenNode> = emptyList(),
    val ref: Any? = null,
    val focused: Boolean = false,
    val bounds: ScreenRect? = null,
    val viewId: String? = null,
)

enum class ItemKind { INPUT, CARD, BTN, TEXT }

/**
 * One item of the screen list; [node] is what a tap or typing acts on. [name] is what the model sees (up to
 * [ScreenReader.MAX_LABEL]); [tapText] is every word on the control, uncut, for the risk check.
 * [parts] holds the merged non-blank texts in tree order, distinct.
 */
data class OutlineLine(
    val id: Int,
    val label: String,
    val node: ScreenNode,
    val name: String = label,
    val tapText: String = label,
    /** A tap does something: this node or a parent is tappable. */
    val tappable: Boolean = true,
    val kind: ItemKind = ItemKind.TEXT,
    val parts: List<String> = emptyList(),
)

sealed interface ScreenReading {
    /** [text] is the numbered list the model reads; [lines] are what its ids refer to. */
    class Outline(val text: String, val lines: List<OutlineLine>, val pkg: String = "", val scroll: ScreenNode? = null) : ScreenReading
    class Denied(val pkg: String) : ScreenReading
    data object Empty : ScreenReading
}

data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** What the screen tools touch: injected so tests can fake it. */
interface ScreenControl {
    fun enabled(): Boolean
    fun read(maxLines: Int = ScreenReader.MAX_LINES): ScreenReading

    fun tap(id: Int): Boolean
    fun type(id: Int, text: String): Boolean
    fun scroll(forward: Boolean): Boolean
    fun press(button: String): Boolean
    fun submit(id: Int): Boolean = false
    fun bounds(id: Int): ScreenRect? = null
    fun frontPackage(): String? = null
    fun appOpened() {}
}

object NoScreen : ScreenControl {
    override fun enabled() = false
    override fun read(maxLines: Int): ScreenReading = ScreenReading.Empty
    override fun tap(id: Int) = false
    override fun type(id: Int, text: String) = false
    override fun scroll(forward: Boolean) = false
    override fun press(button: String) = false
}

/**
 * Waits until [pkg] is on screen. Without [until], returns once two reads in a row have the same text.
 * With [until], returns on the first read where [until] is true (use this on screens that never stop changing).
 */
suspend fun ScreenControl.readWhenReady(
    pkg: String,
    timeoutMs: Long = 6_000,
    pollMs: Long = 300,
    until: ((ScreenReading.Outline) -> Boolean)? = null,
): ScreenReading.Outline? = withTimeoutOrNull(timeoutMs) {
    var previous: String? = null
    var ready: ScreenReading.Outline? = null
    while (ready == null) {
        val r = read()
        if (r is ScreenReading.Outline && r.pkg == pkg) {
            if (until != null) {
                if (until(r)) ready = r
            } else if (r.text == previous) {
                ready = r
            } else {
                previous = r.text
            }
        } else {
            previous = null
        }
        if (ready == null) delay(pollMs)
    }
    ready
}
