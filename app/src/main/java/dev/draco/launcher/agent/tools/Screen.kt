package dev.draco.launcher.agent.tools

/** Settings → Accessibility is a Settings page, not a runtime dialog; never asked automatically. */
const val ACCESSIBILITY_PERMISSION = "dev.draco.launcher.permission.ACCESSIBILITY"

/** One node of the screen as the outline builder sees it. [ref] is whatever lets the service act on it later. */
class ScreenNode(
    val text: String? = null,
    val desc: String? = null,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val password: Boolean = false,
    val children: List<ScreenNode> = emptyList(),
    val ref: Any? = null,
)

/** One numbered line of the outline; [node] is what `screen_tap` or `screen_type` acts on. */
class OutlineLine(val id: Int, val label: String, val node: ScreenNode)

sealed interface ScreenReading {
    /** [text] is the numbered outline the model reads; [lines] are what its ids refer to. */
    class Outline(val text: String, val lines: List<OutlineLine>, val pkg: String = "") : ScreenReading
    class Denied(val pkg: String) : ScreenReading
    data object Empty : ScreenReading
}

/** What the screen tools touch: injected so tests can fake it. */
interface ScreenControl {
    fun enabled(): Boolean
    fun read(maxLines: Int = ScreenOutline.MAX_LINES): ScreenReading

    /** What line [id] of the last read is (e.g. `button "Send"`), or null if it no longer exists. */
    fun describe(id: Int): String?
    fun tap(id: Int): Boolean
    fun type(id: Int, text: String): Boolean
    fun scroll(forward: Boolean): Boolean
    fun press(button: String): Boolean
}

object NoScreen : ScreenControl {
    override fun enabled() = false
    override fun read(maxLines: Int): ScreenReading = ScreenReading.Empty
    override fun describe(id: Int): String? = null
    override fun tap(id: Int) = false
    override fun type(id: Int, text: String) = false
    override fun scroll(forward: Boolean) = false
    override fun press(button: String) = false
}

/**
 * Turns the screen's node tree into a short numbered outline the 2,048-token phone brain can read: only things
 * that can be tapped, typed into or scrolled, or that show text; at most [MAX_LINES] lines of [MAX_LABEL] chars.
 * Password fields are listed but never typed into (see [PASSWORD_MARK]).
 */
object ScreenOutline {
    const val MAX_LINES = 40
    const val MAX_LABEL = 160
    const val PASSWORD_MARK = "password field (the user types this)"

    /** Payment, wallet, banking-UPI, password-manager and security screens: never read or touched. */
    val DENIED_PACKAGES = setOf(
        "com.google.android.apps.walletnfcrel", "com.google.android.apps.nbu.paisa.user", "com.phonepe.app",
        "net.one97.paytm", "in.org.npci.upiapp", "com.amazon.mShop.android.shopping.payments",
        "com.bitwarden.mobile", "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.lastpass.lpandroid",
        "com.google.android.apps.authenticator2", "com.android.packageinstaller", "com.google.android.packageinstaller",
        "com.google.android.permissioncontroller", "com.android.systemui",
    )

    fun build(pkg: String, root: ScreenNode, maxLines: Int = MAX_LINES): ScreenReading {
        if (pkg in DENIED_PACKAGES) return ScreenReading.Denied(pkg)
        val lines = ArrayList<OutlineLine>()
        fun walk(n: ScreenNode) {
            if (lines.size >= maxLines) return
            val label = labelOf(n)
            val worthIt = n.clickable || n.editable || n.scrollable || n.password || !label.isNullOrBlank()
            // Apps often expose the same label twice (text and description): keep one.
            if (worthIt && !(label != null && lines.lastOrNull()?.label == label)) lines += OutlineLine(lines.size + 1, label.orEmpty().ifBlank { kindOf(n) }, n)
            n.children.forEach(::walk)
        }
        walk(root)
        if (lines.isEmpty()) return ScreenReading.Empty
        return ScreenReading.Outline(lines.joinToString("\n") { "${it.id}. ${kindOf(it.node)} ${quote(it)}".trimEnd() }, lines, pkg)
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
        l.label == kindOf(l.node) -> ""
        else -> "\"${l.label.replace('"', '\'')}\""
    }
}
