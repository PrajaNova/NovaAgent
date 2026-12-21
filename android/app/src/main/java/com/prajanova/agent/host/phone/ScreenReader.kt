package com.prajanova.agent.host.phone

/** Per-app cleanup hook for [ScreenReader]. */
interface AppScreen {
    val pkg: String
    /** Clean the shared list for this app: drop, merge or relabel items. */
    fun clean(items: List<OutlineLine>): List<OutlineLine> = items
}

/**
 * Turns the screen's node tree into a short typed list the phone brain can read: collapses each control
 * with its non-control descendants, drops tiny and unlabeled items, sorts by row then left, dedupes, tags
 * INPUT/CARD/BTN/TEXT, and caps at [MAX_LINES]. Password fields are listed without revealing their text.
 */
object ScreenReader {
    const val MAX_LINES = 40
    const val MAX_LABEL = 160
    const val MAX_SHOWN = 60
    const val PASSWORD_MARK = "password field (the user types this)"

    private const val MIN_WIDTH_DP = 24f
    private const val MIN_HEIGHT_DP = 18f
    private const val ROW_TOLERANCE_DP = 10f
    private const val CARD_HEIGHT_DP = 64f

    /** Payment, wallet, banking-UPI, password-manager and security screens: never read or touched. */
    val DENIED_PACKAGES = setOf(
        "com.google.android.apps.walletnfcrel", "com.google.android.apps.nbu.paisa.user", "com.phonepe.app",
        "net.one97.paytm", "in.org.npci.upiapp", "com.amazon.mShop.android.shopping.payments",
        "com.bitwarden.mobile", "com.x8bit.bitwarden", "com.agilebits.onepassword", "com.lastpass.lpandroid",
        "com.google.android.apps.authenticator2", "com.android.packageinstaller",
        "com.google.android.permissioncontroller", "com.android.systemui",
    )

    private val DENIED_WORDS = Regex("bank|wallet|authenticator", RegexOption.IGNORE_CASE)

    fun denied(pkg: String) = pkg in DENIED_PACKAGES || DENIED_WORDS.containsMatchIn(pkg)

    fun build(
        pkg: String,
        root: ScreenNode,
        maxLines: Int = MAX_LINES,
        density: Float = 1f,
        app: AppScreen? = null,
    ): ScreenReading {
        if (denied(pkg)) return ScreenReading.Denied(pkg)
        val raw = ArrayList<OutlineLine>()
        var lastScroll: ScreenNode? = null

        fun collectDescendant(n: ScreenNode, parts: MutableList<String>, controls: MutableList<ScreenNode>) {
            if (isControl(n)) {
                controls += n
                return
            }
            if (n.scrollable) lastScroll = n
            labelOf(n)?.let { parts += it }
            n.children.forEach { collectDescendant(it, parts, controls) }
        }

        fun walk(n: ScreenNode, inClickable: Boolean) {
            if (n.scrollable) lastScroll = n
            if (isControl(n)) {
                val collected = ArrayList<String>()
                val childControls = ArrayList<ScreenNode>()
                if (!n.password) labelOf(n)?.let { collected += it }
                n.children.forEach { collectDescendant(it, collected, childControls) }
                val parts = collected.distinct()
                val label = parts.joinToString(" | ").take(MAX_LABEL)
                val tappable = n.clickable || inClickable
                raw += OutlineLine(
                    id = 0,
                    label = label,
                    node = n,
                    name = label,
                    tapText = wordsOn(n),
                    tappable = tappable,
                    kind = kindOf(n, parts, tappable, density),
                    parts = parts,
                )
                childControls.forEach { walk(it, inClickable || n.clickable) }
                return
            }
            labelOf(n)?.let { text ->
                raw += OutlineLine(
                    id = 0,
                    label = text,
                    node = n,
                    name = text,
                    tapText = listOfNotNull(n.text, n.desc).filter { it.isNotBlank() }.joinToString(" "),
                    tappable = false,
                    kind = ItemKind.TEXT,
                    parts = listOf(text),
                )
            }
            n.children.forEach { walk(it, inClickable) }
        }

        walk(root, false)
        val filtered = raw.filter { keep(it, density) }
        val sorted = sortByPosition(filtered, density)
        val deduped = dedupe(sorted)
        val cleaned = (app?.clean(deduped) ?: deduped)
            .take(maxLines)
            .mapIndexed { i, item -> item.copy(id = i + 1) }
        if (cleaned.isEmpty()) return ScreenReading.Empty
        return ScreenReading.Outline(format(cleaned), cleaned, pkg, lastScroll)
    }

    fun format(lines: List<OutlineLine>): String = lines.joinToString("\n") { l ->
        val state = stateOf(l.node)?.let { on -> if (on) " (on)" else " (off)" }.orEmpty()
        val shown = when {
            l.node.password -> "($PASSWORD_MARK)"
            l.name.length > MAX_SHOWN -> l.name.take(MAX_SHOWN) + "…"
            else -> l.name
        }
        if (l.kind == ItemKind.TEXT && !l.tappable) "- $shown$state"
        else "[${l.id}] (${l.kind}) $shown$state".trimEnd()
    }

    private fun isControl(n: ScreenNode) = n.clickable || n.editable || n.password

    private fun keep(item: OutlineLine, density: Float): Boolean {
        val b = item.node.bounds ?: return true
        // Only filter controls by size; tiny TEXT nodes (e.g. WhatsApp times like "11:37") must stay.
        if (!isControl(item.node)) return true
        val w = b.right - b.left
        val h = b.bottom - b.top
        if (w < MIN_WIDTH_DP * density || h < MIN_HEIGHT_DP * density) return false
        if (item.parts.isEmpty() && !item.node.editable && !item.node.password) return false
        return true
    }

    private fun sortByPosition(items: List<OutlineLine>, density: Float): List<OutlineLine> {
        if (items.any { it.node.bounds == null }) return items
        val rowTol = ROW_TOLERANCE_DP * density
        val byTop = items.sortedBy { it.node.bounds!!.top }
        val sorted = ArrayList<OutlineLine>(byTop.size)
        val row = ArrayList<OutlineLine>()
        var rowTop = 0
        for (item in byTop) {
            val top = item.node.bounds!!.top
            if (row.isEmpty()) {
                rowTop = top
            } else if (top - rowTop > rowTol) {
                sorted.addAll(row.sortedBy { it.node.bounds!!.left })
                row.clear()
                rowTop = top
            }
            row += item
        }
        if (row.isNotEmpty()) sorted.addAll(row.sortedBy { it.node.bounds!!.left })
        return sorted
    }

    private fun dedupe(items: List<OutlineLine>): List<OutlineLine> {
        val kept = ArrayList<OutlineLine>(items.size)
        for (item in items) {
            if (item.label.isNotEmpty()) {
                if (kept.lastOrNull()?.label == item.label) continue
                val b = item.node.bounds
                if (b != null && kept.any { prev ->
                        prev.label == item.label && prev.node.bounds?.let { inside(b, it) } == true
                    }
                ) continue
            }
            kept += item
        }
        return kept
    }

    private fun inside(inner: ScreenRect, outer: ScreenRect): Boolean =
        inner.left >= outer.left && inner.top >= outer.top &&
            inner.right <= outer.right && inner.bottom <= outer.bottom

    private fun kindOf(n: ScreenNode, parts: List<String>, tappable: Boolean, density: Float): ItemKind {
        val height = n.bounds?.let { it.bottom - it.top } ?: 0
        return when {
            n.editable || n.password -> ItemKind.INPUT
            tappable && (height > CARD_HEIGHT_DP * density || parts.size >= 2) -> ItemKind.CARD
            tappable -> ItemKind.BTN
            else -> ItemKind.TEXT
        }
    }

    /** The node's text and description, and those of everything inside it that isn't a control of its own. */
    private fun wordsOn(n: ScreenNode): String =
        (listOfNotNull(if (n.password) null else n.text, n.desc) + n.children.filterNot(::isControl).map(::wordsOn))
            .filter { it.isNotBlank() }.joinToString(" ")

    private fun stateOf(n: ScreenNode): Boolean? =
        n.checked ?: if (n.clickable) n.children.filterNot(::isControl).firstNotNullOfOrNull(::stateIn) else null

    private fun stateIn(n: ScreenNode): Boolean? =
        n.checked ?: n.children.filterNot(::isControl).firstNotNullOfOrNull(::stateIn)

    private fun labelOf(n: ScreenNode): String? =
        (n.text?.takeIf { it.isNotBlank() } ?: n.desc?.takeIf { it.isNotBlank() })
            ?.replace('\n', ' ')?.trim()?.take(MAX_LABEL)
}
