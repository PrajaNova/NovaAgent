package com.prajanova.agent.host.apptools.notifications

import com.prajanova.agent.core.ToolCall

/** One group of a "What did I miss" reply, shown as cards under it. */
data class DigestSection(val kind: String, val title: String, val items: List<DigestItem>)

/** [replyTo]: the sender's name when the notification can be answered (the card shows Reply). */
data class DigestItem(val title: String, val text: String, val replyTo: String? = null)

/**
 * The digest for a turn that answered "what did I miss": built from the same notifications the `notifications` tool
 * read (`summary` or `read` without a `who`, the general catch-up). A question about one person or app gets none.
 * Messages that can be answered come first, as "messages"; the rest are grouped by app as "notifications".
 */
object Digest {
    const val MAX_ITEMS = 20

    fun isCatchUp(call: ToolCall): Boolean {
        if (call.tool != "notifications") return false
        val action = call.args["action"]?.trim()?.lowercase()
        return (action == "summary" || action == "read") && call.args["who"].isNullOrBlank()
    }

    fun build(items: List<NoticeView>): List<DigestSection> {
        val shown = items.take(MAX_ITEMS)
        if (shown.isEmpty()) return emptyList()
        val (messages, others) = shown.partition { it.canReply }
        return buildList {
            if (messages.isNotEmpty()) {
                add(DigestSection("messages", "Messages", messages.map { DigestItem(it.title, it.text, replyTo = it.title.ifBlank { null }) }))
            }
            for ((app, group) in others.groupBy { it.app }) {
                add(DigestSection("notifications", app, group.map { DigestItem(it.title.ifBlank { app }, it.text) }))
            }
        }
    }
}
