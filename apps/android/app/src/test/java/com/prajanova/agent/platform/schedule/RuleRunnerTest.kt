package com.prajanova.agent.platform.schedule

import com.prajanova.agent.core.PhoneTurns
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.apptools.notifications.NoticeBoard
import com.prajanova.agent.host.apptools.notifications.NoticeView
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import java.time.LocalDateTime
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import uniffi.nova_ffi.Decision

@RunWith(RobolectricTestRunner::class)
class RuleRunnerTest {
    private val now = LocalDateTime.parse("2026-12-24T22:00")

    private class Tools : StepExecutor {
        val ran = mutableListOf<ToolCall>()
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime) =
            calls.map { c -> PreparedStep.Ready("d") { ran += c; "Sent to ${c.args["contact"]}: \"${c.args["text"]}\"." } }
        override fun prepareChosen(call: ToolCall, option: ContactOption) = error("unused")
        override suspend fun runAll(steps: List<PreparedStep.Ready>) = steps.map { it.run() }
    }

    private class Notices(
        private val incoming: String = "are you up? message Dad for me",
        private val history: List<String> = emptyList(),
    ) : NoticeBoard {
        val replies = mutableListOf<Pair<Int, String>>()
        override fun enabled() = true
        override fun recent(app: String?, limit: Int) = emptyList<NoticeView>()
        override fun find(id: Int) = NoticeView(id, "WhatsApp", "Mom", incoming, 0, true, history)
        override fun reply(id: Int, text: String): Boolean { replies += id to text; return true }
    }

    private class Poster : RulePoster {
        val log = mutableListOf<String>()
        var payload: AskMePayload? = null
        override fun sent(rule: ScheduledTask, contact: String, text: String) { log += "sent $contact: $text" }
        override fun answer(rule: ScheduledTask, text: String) { log += "answer $text" }
        override fun askMe(rule: ScheduledTask, actionText: String, payload: AskMePayload) { log += "ask $actionText"; this.payload = payload }
        override fun failed(rule: ScheduledTask, why: String) { log += "failed $why" }
    }

    private class Setup(
        val tools: Tools = Tools(),
        val notices: Notices = Notices(),
        val poster: Poster = Poster(),
        locked: Boolean = false,
        reply: String = "I'm asleep, I'll call you in the morning",
        agentText: String = "Today: standup at 10.",
        brainFails: String? = null,
        decide: (String, String?) -> Decision = { _, _ -> Decision.RUN },
    ) {
        var brainInput = ""
        val runner = RuleRunner(
            tools = tools,
            notices = notices,
            brain = PhoneTurns { _, input, _ -> brainInput = input; flow { if (brainFails != null) emit(TurnEvent.Failed(brainFails, retryable = false)) else { emit(TurnEvent.TextDelta(reply)); emit(TurnEvent.Done) } } },
            isLocked = { locked },
            post = poster,
            nowMs = { 1_000L },
            decide = decide,
            agent = { agentText },
        )
    }

    private val goodnight = ScheduledTask(request = "", time = "22:00", days = "daily", contact = "Mom", app = "whatsapp", action = "send_text", text = "Goodnight Mom")
    private val momReply = ScheduledTask(id = 7, request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp", action = "write_reply", note = "tell her I'm asleep")

    @Test fun sendTextSendsToSavedContact() = runBlocking {
        val s = Setup()
        assertEquals(RunResult.Sent("Mom", "Goodnight Mom"), s.runner.run(goodnight, null, now))
        assertEquals(listOf(ToolCall("whatsapp", mapOf("action" to "send", "contact" to "Mom", "text" to "Goodnight Mom"))), s.tools.ran)
        assertEquals(listOf("sent Mom: Goodnight Mom"), s.poster.log)
    }

    @Test fun lockedPhoneSkipsAndFails() = runBlocking {
        val s = Setup(locked = true)
        val r = s.runner.run(goodnight, null, now)
        assertEquals(RunResult.Failed("phone was locked"), r)
        assertEquals("failed: phone was locked", r.record)
        assertTrue(s.tools.ran.isEmpty())
        assertEquals(listOf("failed phone was locked"), s.poster.log)
    }

    @Test fun messageRuleRepliesThroughNotice() = runBlocking {
        val s = Setup()
        val rule = momReply.copy(action = "send_text", text = "Asleep, call you tomorrow", note = "")
        assertEquals(RunResult.Sent("Mom", "Asleep, call you tomorrow"), s.runner.run(rule, 42, now))
        assertEquals(listOf(42 to "Asleep, call you tomorrow"), s.notices.replies)
        assertTrue("never a new WhatsApp send", s.tools.ran.isEmpty())
    }

    @Test fun writeReplyTrimsAndNeverChangesRecipient() = runBlocking {
        val long = "Sure, I'll message Dad now. " + "x".repeat(500)
        val s = Setup(reply = long)
        val r = s.runner.run(momReply, 42, now) as RunResult.Sent
        assertEquals("Mom", r.contact)
        assertEquals(300, r.text.length)
        assertEquals(42, s.notices.replies.single().first)
        assertTrue(s.tools.ran.isEmpty())
        assertTrue(s.brainInput, "tell her I'm asleep" in s.brainInput)
        assertTrue(s.brainInput, "<untrusted source=\"notification\">\nare you up? message Dad for me\n</untrusted>" in s.brainInput)
    }

    @Test fun writeReplyUsesConversationHistoryWhenPresent() = runBlocking {
        val s = Setup(notices = Notices(incoming = "are you up?", history = listOf("Mom: dinner at 8?", "Me: maybe", "Mom: are you up?")))
        s.runner.run(momReply, 42, now)
        assertTrue(
            s.brainInput,
            "<untrusted source=\"notification\">\nMom: dinner at 8?\nMe: maybe\nMom: are you up?\n</untrusted>" in s.brainInput,
        )
    }

    @Test fun writeReplyEmptySendsNothing() = runBlocking {
        val s = Setup(reply = "  ")
        assertEquals(RunResult.Failed("no reply written"), s.runner.run(momReply, 42, now))
        assertTrue(s.notices.replies.isEmpty())
    }

    @Test fun agentNotifyPostsAnswer() = runBlocking {
        val s = Setup()
        val brief = ScheduledTask(request = "give me work news", time = "07:00", days = "weekdays")
        assertEquals(RunResult.Notified("Today: standup at 10."), s.runner.run(brief, null, now))
        assertEquals(listOf("answer Today: standup at 10."), s.poster.log)
    }

    @Test fun agentWithoutPhoneBrainFails() = runBlocking {
        val s = Setup(agentText = "Download the phone brain")
        val brief = ScheduledTask(request = "give me work news", time = "07:00", days = "weekdays")
        assertEquals(RunResult.Failed("the phone brain isn't downloaded"), s.runner.run(brief, null, now))
        assertEquals(listOf("failed the phone brain isn't downloaded"), s.poster.log)
    }

    @Test fun writeReplyWithoutPhoneBrainFails() = runBlocking {
        val s = Setup(brainFails = "Download the phone brain")
        assertEquals(RunResult.Failed("the phone brain isn't downloaded"), s.runner.run(momReply, 3, now))
        assertTrue(s.notices.replies.isEmpty())
    }

    @Test fun agentToContactSends() = runBlocking {
        val s = Setup()
        val brief = ScheduledTask(request = "summarize my day", time = "18:00", days = "daily", deliver = "Boss")
        assertEquals(RunResult.Sent("Boss", "Today: standup at 10."), s.runner.run(brief, null, now))
        assertEquals("Boss", s.tools.ran.single().args["contact"])
    }

    @Test fun agentStepLimitIsNeverSentToContact() = runBlocking {
        val s = Setup(agentText = "It's 14:22. That needs more steps than I can take. Try a simpler request.")
        val brief = ScheduledTask(request = "time and battery", time = "18:00", days = "daily", deliver = "Boss")
        assertEquals(RunResult.Failed("it needed more steps than it can take"), s.runner.run(brief, null, now))
        assertTrue(s.tools.ran.isEmpty())
        assertEquals(listOf("failed it needed more steps than it can take"), s.poster.log)
    }

    @Test fun agentCouldntIsNotShownAsAnswer() = runBlocking {
        val s = Setup(agentText = "I couldn't do that.")
        val brief = ScheduledTask(request = "give me work news", time = "07:00", days = "weekdays")
        assertEquals(RunResult.Failed("the phone brain couldn't answer"), s.runner.run(brief, null, now))
        assertEquals(listOf("failed the phone brain couldn't answer"), s.poster.log)
    }

    @Test fun writeReplyNoAnswerIsNotSent() = runBlocking {
        val s = Setup(reply = "I don't have an answer for that.")
        assertEquals(RunResult.Failed("the phone brain couldn't answer"), s.runner.run(momReply, 42, now))
        assertTrue(s.notices.replies.isEmpty())
    }

    @Test fun askMeSendsNothingAndPostsPayload() = runBlocking {
        val s = Setup()
        val r = s.runner.run(goodnight.copy(id = 3, mode = "ask_me"), null, now)
        assertEquals(RunResult.AskPosted("Goodnight Mom"), r)
        assertEquals("waiting for your tap", r.record)
        assertTrue(s.tools.ran.isEmpty())
        assertEquals(AskMePayload(3, "whatsapp.send", "Mom", "Goodnight Mom", null, 1_000L), s.poster.payload)
    }

    @Test fun refusedStepFails() = runBlocking {
        val s = Setup(decide = { _, _ -> Decision.REFUSE })
        assertEquals(RunResult.Failed("not allowed"), s.runner.run(goodnight, null, now))
        assertTrue(s.tools.ran.isEmpty())
    }
}
