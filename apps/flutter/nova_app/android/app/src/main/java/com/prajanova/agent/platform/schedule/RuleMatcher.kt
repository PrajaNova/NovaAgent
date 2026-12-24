package com.prajanova.agent.platform.schedule

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ScheduledTask

/**
 * Decides whether a new notification fires a message rule ("when Mom messages me"). Only one-to-one chats in the
 * rule's app, whose title is the rule's contact (case, emoji and "(2 messages)" ignored), inside its time window.
 * A rule fires at most once per chat every 15 minutes, and never on the re-post WhatsApp makes after our own reply,
 * so two auto-repliers can't ping-pong. Does no model work: a match only starts the background job.
 */
class RuleMatcher(
    private val rules: () -> List<ScheduledTask>,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val enqueue: (ruleId: Long, noticeId: Int) -> Unit,
    private val inWindow: (from: String, to: String, hhmm: String) -> Boolean = CoreHolder::ruleInWindow,
) {
    private val lastFired = HashMap<Pair<Long, String>, Long>()
    private val ownReplies = HashMap<Int, Long>()

    @Synchronized
    fun onPosted(pkg: String, title: String, isGroup: Boolean, noticeId: Int, hhmm: String) {
        if (isGroup || ':' in title) return
        val now = nowMs()
        ownReplies[noticeId]?.let { if (now - it < OWN_REPLY_MS) return }
        val who = normalise(title)
        if (who.isEmpty()) return
        for (rule in rules()) {
            if (!rule.enabled || rule.isTimed) continue
            if (pkg !in packagesFor(rule.app)) continue
            if (normalise(rule.contact) != who) continue
            if (!inWindow(rule.windowFrom, rule.windowTo, hhmm)) continue
            val key = rule.id to who
            lastFired[key]?.let { if (now - it < COOLDOWN_MS) continue }
            lastFired[key] = now
            enqueue(rule.id, noticeId)
        }
    }

    /** Our own reply went into [noticeId]'s chat; the app's re-post of that chat is not a new message. */
    @Synchronized
    fun markOwnReply(noticeId: Int) {
        ownReplies[noticeId] = nowMs()
    }

    companion object {
        const val COOLDOWN_MS = 900_000L
        const val OWN_REPLY_MS = 60_000L
        private val COUNT = Regex("\\(\\d+ (new )?messages?\\)", RegexOption.IGNORE_CASE)

        fun normalise(name: String): String = COUNT.replace(name, "")
            .lowercase()
            .filter { it.isLetterOrDigit() || it.isWhitespace() }
            .trim()
            .replace(Regex("\\s+"), " ")

        fun packagesFor(app: String): Set<String> = when (app.ifEmpty { "whatsapp" }) {
            "whatsapp" -> setOf("com.whatsapp", "com.whatsapp.w4b")
            else -> emptySet()
        }
    }
}
