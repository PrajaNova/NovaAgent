package com.prajanova.agent.platform.schedule

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.PhoneTurns
import com.prajanova.agent.core.PhoneBrain
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.core.sanitizeMarkup
import com.prajanova.agent.host.apptools.notifications.NoticeBoard
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import java.time.LocalDateTime
import uniffi.nova_ffi.Decision

/** How a fired rule went; [record] is what the Schedule list shows as its last run. */
sealed interface RunResult {
    val record: String

    /** What the rule's history shows for this run. */
    val detail: String

    data class Sent(val contact: String, val text: String) : RunResult {
        override val record get() = "sent"
        override val detail get() = "Sent to $contact: “$text”"
    }
    data class Notified(val text: String) : RunResult {
        override val record get() = "notified"
        override val detail get() = text
    }
    data class AskPosted(val text: String) : RunResult {
        override val record get() = "waiting for your tap"
        override val detail get() = text
    }
    data class Failed(val why: String) : RunResult {
        override val record get() = "failed: $why"
        override val detail get() = why
    }
}

/** What an "ask me first" notification's Send button will do once tapped. */
data class AskMePayload(
    val ruleId: Long,
    val actionKey: String,
    val contact: String,
    val text: String,
    val noticeId: Int?,
    val createdMs: Long,
)

/** The notifications a rule run posts. */
interface RulePoster {
    fun sent(rule: ScheduledTask, contact: String, text: String)
    fun answer(rule: ScheduledTask, text: String)
    fun askMe(rule: ScheduledTask, actionText: String, payload: AskMePayload)
    fun failed(rule: ScheduledTask, why: String)
}

/**
 * Runs one fired rule with nobody watching (owner decision 2026-12-23: rules send by themselves). Code does the
 * rule's own send; the model only writes its words. Who gets that message and in which app come from the saved rule
 * alone, so text in an incoming message can change the wording of a reply, never its recipient. The send is checked
 * by `nova-policy` ([decide]); the tools an `agent` rule's model calls are not, for now (owner, 2026-12-24).
 */
class RuleRunner(
    private val tools: StepExecutor,
    private val notices: NoticeBoard,
    private val brain: PhoneTurns,
    private val isLocked: () -> Boolean,
    private val post: RulePoster,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val decide: (String, String?) -> Decision = CoreHolder::decideRuleStep,
    /** Answers an `agent` rule's request through the chat turn loop ([runTask]). */
    private val agent: suspend (String) -> String,
) {
    suspend fun run(rule: ScheduledTask, noticeId: Int?, now: LocalDateTime): RunResult {
        val text = when (rule.action) {
            "send_text" -> rule.text
            "write_reply" -> {
                val incoming = noticeId?.let(notices::find) ?: return fail(rule, "the message is gone")
                val lines = incoming.history.ifEmpty { listOf(incoming.text) }
                val (reply, brainError) = writeReply(rule.note, lines)
                brainError?.let { return fail(rule, brainWhy(it)) }
                notAnAnswer(reply)?.let { return fail(rule, brainWhy(it)) }
                reply.ifEmpty { return fail(rule, "no reply written") }
            }
            else -> {
                val answer = agent(rule.request).trim()
                notAnAnswer(answer)?.let { return fail(rule, brainWhy(it)) }
                answer.ifEmpty { return fail(rule, "no answer") }
            }
        }
        val key = rule.actionKey ?: run {
            post.answer(rule, text)
            return RunResult.Notified(text)
        }
        val contact = recipient(rule)
        if (rule.mode == "ask_me") {
            post.askMe(rule, "Send $contact: \"$text\"", AskMePayload(rule.id, key, contact, text, noticeId, nowMs()))
            return RunResult.AskPosted(text)
        }
        return deliver(rule, key, contact, text, noticeId, now)
    }

    /** Sends [text] by the rule's saved action [key]. Also used by the "ask me first" Send button. */
    suspend fun deliver(rule: ScheduledTask, key: String, contact: String, text: String, noticeId: Int?, now: LocalDateTime): RunResult {
        if (decide(key, rule.actionKey) != Decision.RUN) return fail(rule, "not allowed")
        when (key) {
            "notifications.reply" -> {
                val id = noticeId ?: return fail(rule, "no message to answer")
                if (!notices.reply(id, text)) return fail(rule, "WhatsApp didn't take the reply")
            }
            "whatsapp.send" -> {
                if (isLocked()) return fail(rule, "phone was locked")
                val call = ToolCall("whatsapp", mapOf("action" to "send", "contact" to contact, "text" to text))
                val result = when (val step = tools.prepare(listOf(call), now).single()) {
                    is PreparedStep.Ready -> tools.runAll(listOf(step)).single()
                    is PreparedStep.Unavailable -> return fail(rule, step.message)
                    is PreparedStep.ChooseContact -> return fail(rule, "more than one $contact")
                }
                if (!result.startsWith("Sent to ")) return fail(rule, result)
            }
            else -> return fail(rule, "not allowed")
        }
        post.sent(rule, contact, text)
        return RunResult.Sent(contact, text)
    }

    private fun recipient(rule: ScheduledTask) = if (rule.action == "agent") rule.deliver else rule.contact

    /** The reply, and the phone brain's failure message if it could not write one. */
    private suspend fun writeReply(note: String, messages: List<String>): Pair<String, String?> {
        val reply = StringBuilder()
        var error: String? = null
        brain.run(0, CoreHolder.promptsRuleReply(note, messages.map(::sanitizeMarkup)), emptyList()).collect { event ->
            if (event is TurnEvent.TextDelta) reply.append(event.text)
            if (event is TurnEvent.Failed) error = event.message
        }
        return reply.toString().trim().trim('"').trim().take(MAX_REPLY_CHARS) to error
    }

    private fun brainWhy(message: String) = when (message) {
        PhoneBrain.DOWNLOAD_MESSAGE -> "the phone brain isn't downloaded"
        PhoneBrain.TOO_MANY_STEPS -> "it needed more steps than it can take"
        else -> "the phone brain couldn't answer"
    }

    /** The first app message found anywhere in [text], which then is no answer to send or show. */
    private fun notAnAnswer(text: String): String? = NOT_AN_ANSWER.firstOrNull { it in text }

    private fun fail(rule: ScheduledTask, why: String): RunResult {
        post.failed(rule, why)
        return RunResult.Failed(why)
    }

    companion object {
        const val MAX_REPLY_CHARS = 300

        /**
         * What the phone brain and the turn loop (`NOT_MODEL_OUTPUT` in `nova-brain`) say instead of an answer:
         * never sent to anyone or shown as the answer, even after part of an answer.
         */
        private val NOT_AN_ANSWER = listOf(
            PhoneBrain.DOWNLOAD_MESSAGE,
            PhoneBrain.LOAD_FAILED,
            PhoneBrain.OUT_OF_MEMORY,
            PhoneBrain.GENERATION_FAILED,
            PhoneBrain.TOO_LONG,
            PhoneBrain.TOO_LONG_CHAT,
            PhoneBrain.TOO_MANY_STEPS,
            PhoneBrain.COULDNT,
            PhoneBrain.NO_ANSWER,
            TaskWorker.FAILED,
            TaskWorker.TOO_SLOW,
        )
    }
}
