package com.prajanova.agent.host.apptools.whatsapp

import com.prajanova.agent.host.phone.AppScreen
import com.prajanova.agent.host.phone.ItemKind
import com.prajanova.agent.host.phone.OutlineLine
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading

/** One parsed message line from a WhatsApp chat screen. */
data class ChatLine(val sender: String, val text: String, val time: String)

/** Result of matching a WhatsApp chat name against search results. */
sealed interface ChatPick {
    data class One(val line: OutlineLine) : ChatPick
    data class Several(val names: List<String>) : ChatPick
    data object None : ChatPick
}

/**
 * Cleans WhatsApp and WhatsApp Business outlines into chat cards and sender-labelled message lines.
 * Instantiate once per package in [PKGS].
 */
class WhatsAppScreen(override val pkg: String) : AppScreen {
    companion object {
        val PKGS = listOf("com.whatsapp", "com.whatsapp.w4b")

        private const val SEARCH_BAR_ID = "search_bar_inner_layout"
        private const val SEARCH_MENU_ID = "menuitem_search"
        private const val CHAT_ROW_ID = "contact_row_container"
        private const val ROW_NAME_ID = "conversations_row_contact_name"
        private const val ROW_DATE_ID = "conversations_row_date"
        private const val ROW_MSG_ID = "single_msg_tv"
        private const val CONTACT_PHOTO_ID = "contact_photo"
        private const val CONTACT_SELECTOR_ID = "contact_selector"
        private const val SECTION_TITLE_ID = "title"
        private const val HEADER_ID = "conversation_contact_name"
        private const val MESSAGE_TEXT_ID = "message_text"
        private const val DATE_ID = "date"
        private const val STATUS_ID = "status"
        // ponytail: unverified group sender id (no group on the S22 during capture); re-check on a real group dump.
        private const val GROUP_SENDER_ID = "name_in_group"

        private val OWN_STATUS_WORDS = setOf("delivered", "read", "sent", "pending")
        private val WHITESPACE_RE = Regex("\\s+")
        private const val MIN_PHONE_DIGITS = 8
    }

    private fun id(suffix: String): String = "$pkg:id/$suffix"

    override fun clean(items: List<OutlineLine>): List<OutlineLine> {
        val header = headerFrom(items)
        val screenWidth = items.maxOfOrNull { it.node.bounds?.right ?: 0 } ?: 0
        val out = ArrayList<OutlineLine>(items.size)

        var pendingSender: OutlineLine? = null
        var current: MsgParts? = null

        fun flush() {
            current?.let { out += it.toLine(header, screenWidth) }
            current = null
        }

        fun flushPendingSender() {
            pendingSender?.let { out += it }
            pendingSender = null
        }

        for (item in items) {
            val viewId = item.node.viewId
            when {
                viewId == id(CONTACT_PHOTO_ID) || viewId == id(CONTACT_SELECTOR_ID) -> continue
                viewId == id(GROUP_SENDER_ID) -> {
                    flush()
                    flushPendingSender()
                    pendingSender = item
                }
                viewId == id(MESSAGE_TEXT_ID) -> {
                    flush()
                    current = MsgParts(text = item, sender = pendingSender)
                    pendingSender = null
                }
                viewId == id(DATE_ID) && current != null && current!!.date == null -> {
                    current!!.date = item
                }
                viewId == id(STATUS_ID) && current != null && current!!.status == null -> {
                    current!!.status = item
                }
                else -> {
                    flush()
                    flushPendingSender()
                    out += if (viewId == id(CHAT_ROW_ID)) cleanChatRow(item) else item
                }
            }
        }
        flush()
        flushPendingSender()
        return out
    }

    fun byId(r: ScreenReading.Outline, suffix: String): OutlineLine? {
        val target = id(suffix)
        r.lines.firstOrNull { it.node.viewId == target }?.let { return it }
        if (suffix == SEARCH_BAR_ID) return r.lines.firstOrNull { it.node.viewId == id(SEARCH_MENU_ID) }
        if (suffix == SEARCH_MENU_ID) return r.lines.firstOrNull { it.node.viewId == id(SEARCH_BAR_ID) }
        return null
    }

    fun header(r: ScreenReading.Outline): String? = headerFrom(r.lines)

    fun messages(r: ScreenReading.Outline): List<String> =
        r.lines.filter { it.node.viewId == id(MESSAGE_TEXT_ID) }.map { it.label }

    fun chatLines(r: ScreenReading.Outline): List<ChatLine> =
        r.lines.filter { it.node.viewId == id(MESSAGE_TEXT_ID) }.map { line ->
            val (head, time) = if (line.parts.isNotEmpty()) {
                line.parts[0] to line.parts.getOrNull(1).orEmpty()
            } else {
                val sep = line.label.lastIndexOf(" | ")
                if (sep >= 0) line.label.substring(0, sep) to line.label.substring(sep + 3) else line.label to ""
            }
            val colon = head.indexOf(": ")
            if (colon >= 0) {
                ChatLine(head.substring(0, colon), head.substring(colon + 2), time)
            } else {
                ChatLine("", head, time)
            }
        }

    fun lastOutgoing(r: ScreenReading.Outline): String? =
        chatLines(r).lastOrNull { it.sender == "You" }
            ?.text?.replace(WHITESPACE_RE, " ")?.trim()

    fun pickChat(r: ScreenReading.Outline, name: String): ChatPick {
        val query = normalize(name)
        if (query.isEmpty()) return ChatPick.None

        val candidates = ArrayList<OutlineLine>()
        val titleId = id(SECTION_TITLE_ID)
        val rowId = id(CHAT_ROW_ID)
        for (line in r.lines) {
            if (line.node.viewId == titleId && line.label.trim().equals("MESSAGES", ignoreCase = true)) break
            if (line.kind == ItemKind.CARD && line.node.viewId == rowId) candidates += line
        }

        val exact = candidates.filter { normalize(chatName(it)) == query }
        if (exact.size == 1) return ChatPick.One(exact.single())
        if (exact.size > 1) return ChatPick.Several(exact.map(::chatName))

        val queryDigits = query.filter { it.isDigit() }
        if (queryDigits.length >= MIN_PHONE_DIGITS) {
            val phoneMatches = candidates.filter { chatName(it).filter { c -> c.isDigit() }.endsWith(queryDigits) }
            return when (phoneMatches.size) {
                1 -> ChatPick.One(phoneMatches.single())
                0 -> ChatPick.None
                else -> ChatPick.Several(phoneMatches.map(::chatName))
            }
        }

        val partial = candidates.filter { normalize(chatName(it)).contains(query) }
        return when (partial.size) {
            1 -> ChatPick.One(partial.single())
            0 -> ChatPick.None
            else -> ChatPick.Several(partial.map(::chatName))
        }
    }

    private fun cleanChatRow(item: OutlineLine): OutlineLine {
        val name = findDescendantLabel(item.node, id(ROW_NAME_ID))
        val date = findDescendantLabel(item.node, id(ROW_DATE_ID))
        val msg = findDescendantLabel(item.node, id(ROW_MSG_ID))
        val ordered = listOfNotNull(name, date, msg)
        val parts = ordered.ifEmpty { item.parts }
        val label = parts.joinToString(" | ").take(ScreenReader.MAX_LABEL)
        return item.copy(
            label = label,
            name = label,
            kind = ItemKind.CARD,
            parts = parts,
        )
    }

    private fun headerFrom(lines: List<OutlineLine>): String? {
        val target = id(HEADER_ID)
        lines.firstOrNull { it.node.viewId == target }?.label?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return lines.firstNotNullOfOrNull { findDescendantLabel(it.node, target) }
    }

    private fun findDescendantLabel(node: ScreenNode, targetId: String): String? {
        for (child in node.children) {
            if (child.viewId == targetId) {
                val text = (child.text?.takeIf { it.isNotBlank() } ?: child.desc?.takeIf { it.isNotBlank() })
                    ?.replace('\n', ' ')?.trim()?.take(ScreenReader.MAX_LABEL)
                if (text != null) return text
            }
            findDescendantLabel(child, targetId)?.let { return it }
        }
        return null
    }

    fun chatName(line: OutlineLine): String =
        line.parts.firstOrNull()?.takeIf { it.isNotBlank() } ?: line.label.substringBefore(" | ").trim()

    /** True when [actual] and [expected] name the same chat (case/whitespace-insensitive, or matching phone digits). */
    fun matchesName(actual: String, expected: String): Boolean {
        val a = normalize(actual)
        val e = normalize(expected)
        if (a.isEmpty() || e.isEmpty()) return false
        if (a == e) return true
        val aDigits = a.filter { it.isDigit() }
        val eDigits = e.filter { it.isDigit() }
        return (eDigits.length >= MIN_PHONE_DIGITS && aDigits.endsWith(eDigits)) ||
            (aDigits.length >= MIN_PHONE_DIGITS && eDigits.endsWith(aDigits))
    }

    private fun normalize(s: String): String = s.trim().replace(WHITESPACE_RE, " ").lowercase()

    private class MsgParts(
        val text: OutlineLine,
        val sender: OutlineLine? = null,
        var date: OutlineLine? = null,
        var status: OutlineLine? = null,
    ) {
        fun toLine(header: String?, screenWidth: Int): OutlineLine {
            val ownStatus = status?.label?.trim()?.lowercase() in OWN_STATUS_WORDS
            // ponytail: bubble-side check is only a fallback when status is absent (own ~175 px, incoming ~28 px).
            val isOwn = when {
                ownStatus -> true
                sender != null -> false
                else -> isRightAligned(screenWidth)
            }
            val who = when {
                isOwn -> "You"
                sender != null -> sender.label
                !header.isNullOrBlank() -> header
                else -> "Them"
            }
            val body = text.label
            val head = "$who: $body"
            val parts = listOfNotNull(head, date?.label?.takeIf { it.isNotBlank() })
            val label = parts.joinToString(" | ").take(ScreenReader.MAX_LABEL)
            return text.copy(
                label = label,
                name = label,
                kind = ItemKind.TEXT,
                tappable = false,
                parts = parts,
            )
        }

        private fun isRightAligned(screenWidth: Int): Boolean {
            if (screenWidth <= 0) return false
            val bounds = listOfNotNull(text.node.bounds, date?.node?.bounds, status?.node?.bounds)
            if (bounds.isEmpty()) return false
            val left = bounds.minOf { it.left }
            val right = bounds.maxOf { it.right }
            return if (right == screenWidth) left > screenWidth * 0.15f else (left + right) / 2f > screenWidth / 2f
        }
    }
}
