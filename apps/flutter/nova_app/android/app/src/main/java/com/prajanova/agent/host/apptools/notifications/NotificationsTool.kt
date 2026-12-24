package com.prajanova.agent.host.apptools.notifications

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.AgentTool
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import java.time.LocalDateTime

/**
 * The one notifications tool: `summary` (grouped in the Rust core), `read` (full text), `suggest` (context for
 * the model to write options from) and `reply` (through the notification's own Reply action). Their text is untrusted.
 * The core calls are injected so tests don't need the native library.
 */
open class NotificationsTool(
    private val summarize: (List<NoticeView>) -> String = CoreHolder::noticesSummary,
    private val suggestContext: (List<NoticeView>, Int) -> String? = CoreHolder::noticesSuggestContext,
) : AgentTool {
    companion object Default : NotificationsTool() {
        const val DEFAULT_LIMIT = 5
        const val MAX_LIMIT = 10
        private const val WINDOW = 50
    }

    override val spec = CoreHolder.spec("notifications")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args["action"]?.trim()?.lowercase().orEmpty()
        if (action !in ACTIONS) return PreparedStep.Unavailable(ToolTexts.invalid("unknown action"))
        if (!env.notices.enabled()) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        }
        // Small models copy counts from the summary ("WhatsApp: 2 from Mom" → "Mom 2", "2 from Mom").
        val who = call.args["who"]?.trim()
            ?.replace(Regex("^\\d+\\s+from\\s+", RegexOption.IGNORE_CASE), "")
            ?.replace(Regex("\\s+\\d+$"), "")?.trim()?.ifEmpty { null }
        return when (action) {
            "summary" -> PreparedStep.Ready(ToolTexts.readNoticesDesc(who)) {
                val items = env.notices.recent(who, WINDOW)
                if (items.isEmpty()) ToolTexts.noNotices(who) else summarize(items)
            }
            "read" -> {
                val limit = (call.args["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
                PreparedStep.Ready(ToolTexts.readNoticesDesc(who)) {
                    val items = env.notices.recent(null, WINDOW)
                        .filter { who == null || it.app.contains(who, true) || it.title.contains(who, true) }
                        .take(limit)
                    if (items.isEmpty()) ToolTexts.noNotices(who) else describeNotices(items, System.currentTimeMillis())
                }
            }
            "suggest" -> when (val t = target(call, env, who)) {
                is Target.Fail -> PreparedStep.Unavailable(t.message)
                is Target.Found -> PreparedStep.Ready(ToolTexts.readNoticesDesc(t.notice.title)) {
                    suggestContext(env.notices.recent(null, WINDOW), t.notice.id) ?: ToolTexts.noNotice(t.notice.id)
                }
            }
            else -> when (val t = target(call, env, who)) {
                is Target.Fail -> PreparedStep.Unavailable(t.message)
                is Target.Found -> {
                    val n = t.notice
                    val text = call.args["text"]?.trim().orEmpty()
                    if (text.isEmpty()) {
                        PreparedStep.Unavailable(ToolTexts.askReplyText(n.title))
                    } else {
                        PreparedStep.Ready(ToolTexts.replyDesc(n, text)) {
                            if (env.notices.reply(n.id, text)) ToolTexts.replied(n) else ToolTexts.replyFailed(n.app)
                        }
                    }
                }
            }
        }
    }

    private sealed interface Target {
        class Found(val notice: NoticeView) : Target
        class Fail(val message: String) : Target
    }

    /** `id` if given; else the newest repliable notice matching [who] (exact title, then title contains, then app contains); else the newest repliable one. */
    private fun target(call: ToolCall, env: ToolEnv, who: String?): Target {
        val id = call.args["id"]?.trim()?.toIntOrNull()
        val n = if (id != null) {
            env.notices.find(id) ?: return Target.Fail(ToolTexts.noNotice(id))
        } else {
            val repliable = env.notices.recent(null, WINDOW).filter { it.canReply }
            val match = if (who == null) {
                null
            } else {
                repliable.firstOrNull { it.title.trim().equals(who, true) }
                    ?: repliable.firstOrNull { it.title.contains(who, true) }
                    ?: repliable.firstOrNull { it.app.contains(who, true) }
            }
            // A named person or app that isn't there must not fall back to someone else.
            (if (who == null) repliable.firstOrNull() else match) ?: return Target.Fail(ToolTexts.NO_REPLYABLE)
        }
        return if (n.canReply) Target.Found(n) else Target.Fail(ToolTexts.cantReply(n.app))
    }
}

private val ACTIONS = setOf("summary", "read", "suggest", "reply")

/** One line per notification: id, app, who, text, how long ago. Order and ids are the board's. */
fun describeNotices(items: List<NoticeView>, nowMs: Long): String =
    items.joinToString("\n") { n ->
        val mins = ((nowMs - n.postedMs) / 60_000).coerceAtLeast(0)
        val ago = if (mins < 60) "$mins min ago" else "${mins / 60} h ago"
        "#${n.id} ${n.app} · ${n.title}: ${n.text} ($ago)" + if (n.canReply) "" else " [can't reply]"
    }
