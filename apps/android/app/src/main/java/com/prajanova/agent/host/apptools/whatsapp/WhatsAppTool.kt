package com.prajanova.agent.host.apptools.whatsapp

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.AgentTool
import com.prajanova.agent.host.phone.AppScreens
import com.prajanova.agent.host.phone.NOTIFICATION_ACCESS_PERMISSION
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.ToolEnv
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.needAccessibility
import java.time.LocalDateTime
import kotlinx.coroutines.delay

/** Single WhatsApp app tool: send, read, summarize, reply, and unread. */
open class WhatsAppTool(
    val memory: WhatsAppMemory = WhatsAppMemory(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val openLink: (ToolEnv, String, String) -> Boolean = WhatsAppFlows::openLink,
    private val delayMs: suspend (Long) -> Unit = { delay(it) },
) : AgentTool {
    companion object Default : WhatsAppTool() {
        private const val DEFAULT_READ_COUNT = 5
        private const val DEFAULT_SUMMARIZE_COUNT = 10
        private const val MAX_COUNT = 10
        private const val NOTICE_LIMIT = 10
    }

    override val spec = CoreHolder.spec("whatsapp")
    override val needsUnlocked = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val action = call.args["action"]?.trim()?.lowercase().orEmpty()
        return when (action) {
            "send" -> prepareSend(call, env)
            "read" -> prepareRead(call, env, DEFAULT_READ_COUNT)
            "summarize" -> prepareRead(call, env, DEFAULT_SUMMARIZE_COUNT)
            "reply" -> prepareReply(call, env)
            "unread" -> prepareUnread(env)
            else -> PreparedStep.Unavailable(ToolTexts.invalid("unknown action"))
        }
    }

    private fun prepareSend(call: ToolCall, env: ToolEnv): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        val text = call.args["text"]?.trim().orEmpty()
        if (text.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("message is empty"))
        if (WhatsAppFlows.findWhatsApp(env) == null) return PreparedStep.Unavailable(ToolTexts.NO_WHATSAPP)

        val rawContact = call.args["contact"]?.trim().orEmpty()
        val openNow = if (rawContact.isEmpty()) WhatsAppFlows.currentOpenChat(env) else null
        val target = when {
            rawContact.isNotEmpty() -> rawContact
            openNow != null -> openNow.name
            else -> memory.contactOrLast(nowMs()).orEmpty()
        }
        val descTarget = target.ifEmpty { "current chat" }
        return PreparedStep.Ready(ToolTexts.whatsappSendDesc(descTarget, text)) {
            val isByNumber = WhatsAppFlows.isPhoneNumber(target)
            val opened = when {
                target.isEmpty() -> return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                isByNumber -> WhatsAppFlows.openChatByNumber(env, target, text, openLink)
                openNow != null && rawContact.isEmpty() -> {
                    WhatsAppFlows.currentOpenChat(env) ?: WhatsAppFlows.openChat(env, target)
                }
                else -> WhatsAppFlows.openChat(env, target)
            }
            when (opened) {
                is ChatOpen.Several -> ToolTexts.whatsappSeveral(opened.names)
                ChatOpen.NotFound -> ToolTexts.whatsappNotFound(target)
                is ChatOpen.Failed -> opened.why
                is ChatOpen.Opened -> {
                    val (ok, msg) = WhatsAppFlows.sendInOpenChat(env, opened, text, alreadyFilled = isByNumber, delayMs = delayMs)
                    if (ok) memory.remember(opened.name, nowMs())
                    msg
                }
            }
        }
    }

    private fun prepareRead(call: ToolCall, env: ToolEnv, defaultCount: Int): PreparedStep {
        if (!env.screen.enabled()) return needAccessibility()
        if (WhatsAppFlows.findWhatsApp(env) == null) return PreparedStep.Unavailable(ToolTexts.NO_WHATSAPP)

        val rawContact = call.args["contact"]?.trim().orEmpty()
        val count = (call.args["count"]?.toIntOrNull() ?: defaultCount).coerceIn(1, MAX_COUNT)
        return PreparedStep.Ready(ToolTexts.whatsappReadDesc(rawContact)) {
            val opened = if (rawContact.isEmpty()) {
                WhatsAppFlows.currentOpenChat(env) ?: run {
                    val last = memory.contactOrLast(nowMs()) ?: return@Ready ToolTexts.WHATSAPP_WHICH_CHAT
                    WhatsAppFlows.openChat(env, last)
                }
            } else if (WhatsAppFlows.isPhoneNumber(rawContact)) {
                WhatsAppFlows.openChatByNumber(env, rawContact, linkOpener = openLink)
            } else {
                WhatsAppFlows.openChat(env, rawContact)
            }
            when (opened) {
                is ChatOpen.Several -> ToolTexts.whatsappSeveral(opened.names)
                ChatOpen.NotFound -> ToolTexts.whatsappNotFound(rawContact)
                is ChatOpen.Failed -> opened.why
                is ChatOpen.Opened -> {
                    memory.remember(opened.name, nowMs())
                    val wa = AppScreens.forPkg(opened.screen.pkg) as WhatsAppScreen
                    WhatsAppFlows.readOpenChat(wa, opened.name, opened.screen, count)
                }
            }
        }
    }

    private fun prepareReply(call: ToolCall, env: ToolEnv): PreparedStep {
        if (!env.notices.enabled()) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        }
        val text = call.args["text"]?.trim().orEmpty()
        if (text.isEmpty()) return PreparedStep.Unavailable(ToolTexts.invalid("message is empty"))
        val notice = env.notices.recent("WhatsApp", NOTICE_LIMIT).firstOrNull { it.canReply }
            ?: return PreparedStep.Unavailable(ToolTexts.WHATSAPP_NO_REPLY)
        return PreparedStep.Ready(ToolTexts.whatsappReplyDesc(notice.title, text)) {
            if (env.notices.reply(notice.id, text)) {
                memory.remember(notice.title, nowMs())
                ToolTexts.whatsappReplied(notice.title, text)
            } else {
                ToolTexts.replyFailed(notice.app)
            }
        }
    }

    private fun prepareUnread(env: ToolEnv): PreparedStep {
        if (!env.notices.enabled()) {
            return PreparedStep.Unavailable(ToolTexts.NEED_NOTIFICATION_ACCESS, NOTIFICATION_ACCESS_PERMISSION)
        }
        return PreparedStep.Ready(ToolTexts.WHATSAPP_UNREAD_DESC) {
            val items = env.notices.recent("WhatsApp", NOTICE_LIMIT)
            if (items.isEmpty()) {
                ToolTexts.WHATSAPP_NO_UNREAD
            } else {
                memory.remember(items.first().title, nowMs())
                ToolTexts.whatsappUnread(items.groupBy { it.title })
            }
        }
    }
}
