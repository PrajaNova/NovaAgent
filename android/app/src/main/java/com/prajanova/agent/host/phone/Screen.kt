package com.prajanova.agent.host.phone

/** Settings → Accessibility is a Settings page, not a runtime dialog; never asked automatically. */
const val ACCESSIBILITY_PERMISSION = "com.prajanova.agent.permission.ACCESSIBILITY"

/** One node of the screen as the outline builder sees it. [ref] is whatever lets the service act on it later. */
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
)

/**
 * One numbered line of the outline; [node] is what a tap or typing acts on. [name] is what the model sees: the
 * node's own label, else its children's text for a simple row, else empty. [tapText] is every word on the control a
 * tap here would press (this node or its nearest tappable parent), uncut, for the risk check. [covered] lines are already part of their row's name, so not shown.
 */
class OutlineLine(
    val id: Int,
    val label: String,
    val node: ScreenNode,
    val name: String = label,
    val tapText: String = label,
    val covered: Boolean = false,
    /** A tap does something: this node or a parent is tappable. */
    val tappable: Boolean = true,
)

sealed interface ScreenReading {
    /** [text] is the numbered outline the model reads; [lines] are what its ids refer to. */
    class Outline(val text: String, val lines: List<OutlineLine>, val pkg: String = "") : ScreenReading
    class Denied(val pkg: String) : ScreenReading
    data object Empty : ScreenReading
}

data class ScreenRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** What the screen tools touch: injected so tests can fake it. */
interface ScreenControl {
    fun enabled(): Boolean
    fun read(maxLines: Int = ScreenOutline.MAX_LINES): ScreenReading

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
 * Turns the screen's node tree into a short numbered outline the phone brain can read: only things
 * that can be tapped, typed into or scrolled, or that show text; at most [MAX_LINES] lines.
 * The model sees [MAX_SHOWN] chars of a label; [OutlineLine.label] keeps up to [MAX_LABEL] (route cards need them).
 * Password fields are listed but never typed into (see [PASSWORD_MARK]).
 */
object ScreenOutline {
    const val MAX_LINES = 40
    const val MAX_LABEL = 160
    const val MAX_SHOWN = 60
    private const val MAX_ROW_TEXTS = 6
    const val PASSWORD_MARK = "password field (the user types this)"

    /** Payment, wallet, banking-UPI, password-manager and security screens: never read or touched. */
    val DENIED_PACKAGES = setOf(
        "com.google.android.apps.walletnfcrel", "com.google.android.apps.nbu.paisa.user", "com.phonepe.app",
        "net.one97.paytm", "in.org.npci.upiapp", "com.amazon.mShop.android.shopping.payments",
        "com.bitwarden.mobile", "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.lastpass.lpandroid",
        "com.google.android.apps.authenticator2", "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller", "com.android.systemui",
    )

    private val DENIED_WORDS = Regex("bank|wallet|authenticator", RegexOption.IGNORE_CASE)

    fun denied(pkg: String) = pkg in DENIED_PACKAGES || DENIED_WORDS.containsMatchIn(pkg)

    fun build(pkg: String, root: ScreenNode, maxLines: Int = MAX_LINES): ScreenReading {
        if (denied(pkg)) return ScreenReading.Denied(pkg)
        val lines = ArrayList<OutlineLine>()

        /** [button] is every word on the nearest tappable parent; [covered] when that parent is named by its children. */
        fun walk(n: ScreenNode, button: String, covered: Boolean, inButton: Boolean) {
            if (lines.size >= maxLines) return
            val label = labelOf(n)
            val rowName = if (label == null && n.clickable && !n.scrollable && !n.editable) rowName(n) else null
            val name = label ?: rowName.orEmpty()
            val words = if (n.clickable) wordsOn(n) else button
            val isSwitch = n.checked != null && !covered // in a covered row, the row shows it
            val worthIt = n.clickable || n.editable || n.scrollable || n.password || isSwitch || !label.isNullOrBlank()
            // Apps often expose the same label twice (text and description): keep one.
            if (worthIt && !(label != null && lines.lastOrNull()?.label == label)) {
                lines += OutlineLine(
                    lines.size + 1, label.orEmpty().ifBlank { kindOf(n) }, n, name,
                    tapText = if (n.clickable) words else "${n.text.orEmpty()} ${n.desc.orEmpty()} $words".trim(),
                    tappable = n.clickable || inButton,
                    covered = covered && !n.clickable && !n.editable && !n.scrollable && !n.password,
                )
            }
            n.children.forEach { walk(it, words, if (n.clickable) rowName != null else covered, inButton || n.clickable) }
        }
        walk(root, "", false, false)
        if (lines.isEmpty()) return ScreenReading.Empty
        val text = lines.filterNot { it.covered || (it.name.isEmpty() && kindOf(it.node) == "list") }.joinToString("\n") { 
            val state = stateOf(it.node)?.let { on -> if (on) " (on)" else " (off)" }.orEmpty()
            // Only what can be acted on gets a number, so the model can't pick plain text.
            if (kindOf(it.node) == "text" && !it.tappable) "- ${quote(it)}$state"
            else "${it.id}. ${kindOf(it.node)} ${quote(it)}".trimEnd() + state
        }
        return ScreenReading.Outline(text, lines, pkg)
    }

    /** The node's text and description, and those of everything inside it that isn't a control of its own. */
    private fun wordsOn(n: ScreenNode): String =
        (listOfNotNull(n.text, n.desc) + n.children.filterNot { it.clickable || it.editable || it.password }.map(::wordsOn))
            .filter { it.isNotBlank() }.joinToString(" ")

    private fun stateOf(n: ScreenNode): Boolean? =
        n.checked ?: if (n.clickable) n.children.filterNot { it.clickable }.firstNotNullOfOrNull(::stateIn) else null

    private fun stateIn(n: ScreenNode): Boolean? = n.checked ?: n.children.filterNot { it.clickable }.firstNotNullOfOrNull(::stateIn)

    /** The joined texts inside a row, or null when it holds other controls or too much to be one row. */
    private fun rowName(row: ScreenNode): String? {
        val texts = ArrayList<String>()
        fun collect(n: ScreenNode): Boolean {
            if (n.clickable || n.editable || n.scrollable || n.password) return false
            labelOf(n)?.let { texts += it }
            return n.children.all(::collect)
        }
        if (!row.children.all(::collect) || texts.isEmpty() || texts.size > MAX_ROW_TEXTS) return null
        return texts.distinct().joinToString(", ").take(MAX_LABEL)
    }

    private fun labelOf(n: ScreenNode): String? =
        (n.text?.takeIf { it.isNotBlank() } ?: n.desc?.takeIf { it.isNotBlank() })
            ?.replace('\n', ' ')?.trim()?.take(MAX_LABEL)

    private fun kindOf(n: ScreenNode) = when {
        n.password -> "password"
        n.editable -> "input"
        n.clickable -> "button"
        n.scrollable -> "list"
        else -> "text"
    }

    private fun quote(l: OutlineLine) = when {
        l.node.password -> "($PASSWORD_MARK)"
        l.name.isEmpty() -> ""
        else -> {
            val shown = if (l.name.length > MAX_SHOWN) l.name.take(MAX_SHOWN) + "…" else l.name
            "\"${shown.replace('"', '\'')}\""
        }
    }
}
