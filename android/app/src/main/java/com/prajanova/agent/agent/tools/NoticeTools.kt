package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import java.time.ZoneId

/** Reads the recent notifications NovaAgent has seen (WhatsApp, SMS, mail...). Their text is untrusted. */
object ReadNotifications : AgentTool {
    const val DEFAULT_LIMIT = 5
    const val MAX_LIMIT = 10

    override val spec = ToolSpec(
        "read_notifications",
        "Read the user's recent notifications (messages from WhatsApp, SMS, mail...), newest first. Each has an id.",
        listOf(
            str("app", "Only this app, e.g. WhatsApp", false),
            ParamSpec("limit", ParamType.INT, "How many (1-10)", false),
        ),
    )
    override val triggers = words("notification", "notif", "whatsapp", "messages", "new message", "unread", "who messaged", "missed")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.notices.enabled()) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        }
        val app = call.args["app"]
        val limit = (call.args["limit"]?.toIntOrNull() ?: DEFAULT_LIMIT).coerceIn(1, MAX_LIMIT)
        return PreparedStep.Ready(ToolTexts.readNoticesDesc(app), needsConfirm = false) {
            val items = env.notices.recent(app, limit)
            if (items.isEmpty()) ToolTexts.noNotices(app) else describeNotices(items, System.currentTimeMillis())
        }
    }
}

/** One line per notification: id, app, who, text, how long ago. Order and ids are the board's. */
fun describeNotices(items: List<NoticeView>, nowMs: Long): String =
    items.joinToString("\n") { n ->
        val mins = ((nowMs - n.postedMs) / 60_000).coerceAtLeast(0)
        val ago = if (mins < 60) "$mins min ago" else "${mins / 60} h ago"
        "#${n.id} ${n.app} · ${n.title}: ${n.text} ($ago)" + if (n.canReply) "" else " [can't reply]"
    }

/** Answers a notification through its own Reply action, after a tap-only card showing the exact words. */
object ReplyNotification : AgentTool {
    override val spec = ToolSpec(
        "reply_notification",
        "Reply to a message notification (use the id from read_notifications) without opening the app.",
        listOf(
            ParamSpec("id", ParamType.INT, "Notification id from read_notifications"),
            str("text", "The reply"),
        ),
        Risk.CONFIRM,
    )
    override val triggers = words("reply", "respond", "answer", "tell him", "tell her", "tell them")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        if (!env.notices.enabled()) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        }
        val id = call.args.getValue("id").toInt()
        val text = call.args.getValue("text")
        val n = env.notices.find(id) ?: return PreparedStep.Unavailable(ToolTexts.noNotice(id))
        if (!n.canReply) return PreparedStep.Unavailable(ToolTexts.cantReply(n.app))
        return PreparedStep.Ready(ToolTexts.replyDesc(n, text), needsConfirm = true) {
            if (env.notices.reply(id, text)) ToolTexts.replied(n) else ToolTexts.replyFailed(n.app)
        }
    }
}
