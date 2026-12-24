package com.prajanova.agent.platform.accessibility

import com.prajanova.agent.host.phone.ScreenControl
import com.prajanova.agent.host.phone.ScreenNode
import com.prajanova.agent.host.phone.ScreenReader
import com.prajanova.agent.host.phone.ScreenReading
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.core.LlmError
import com.prajanova.agent.core.LlmRequest
import com.prajanova.agent.core.estimatedPromptTokens
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ScreenTaskTest {
    private fun button(text: String?) = ScreenNode(text = text, clickable = true)
    private fun input(text: String) = ScreenNode(text = text, editable = true)

    /** An app whose screen is [nodes]; [onTap] gets the tapped item's text. */
    private class FakeApp(var nodes: List<ScreenNode>, val onTap: FakeApp.(String) -> Unit = {}) : ScreenControl {
        var pkg = PKG
        val log = mutableListOf<String>()
        private var last: ScreenReading.Outline? = null
        override fun enabled() = true
        override fun read(maxLines: Int) = ScreenReader.build(pkg, ScreenNode(children = nodes), maxLines).also { last = it as? ScreenReading.Outline }
        override fun tap(id: Int): Boolean {
            val name = last!!.lines.first { it.id == id }.name
            log += "tap $name"
            onTap(name)
            return true
        }
        override fun type(id: Int, text: String): Boolean {
            log += "type $text"
            nodes = nodes.map { if (it.editable) ScreenNode(text = text, editable = true) else it }
            return true
        }
        override fun scroll(forward: Boolean): Boolean { log += "scroll"; return false }
        override fun press(button: String): Boolean {
            log += button
            if (button == "home") pkg = "com.prajanova.agent"
            return true
        }
    }

    private val requests = mutableListOf<LlmRequest>()
    private val cards = mutableListOf<String>()

    private suspend fun run(
        app: FakeApp, vararg replies: String, contextTokens: Int = 2048, onLaunch: FakeApp.() -> Unit = {}, approve: Boolean = true,
        whileThinking: FakeApp.(Int) -> Unit = {},
    ): String {
        var i = 0
        return ScreenTask(
            generate = { r ->
                requests += r
                app.whileThinking(requests.size)
                val reply = replies[minOf(i++, replies.size - 1)]
                flow { if (reply == "ERROR") throw LlmError.GenerationFailed(RuntimeException("x")) else emit(reply) }
            },
            screen = app,
            apps = { listOf(AppEntry("$PKG/Main#0", "Calculator", PKG, "Main", 0, false)) },
            launch = { app.pkg = PKG; app.onLaunch() },
            options = { com.prajanova.agent.core.LlmOptions(contextTokens = contextTokens) },
        ).run("Calculator", "do it", {}, { cards += it; approve })
    }

    private fun call(name: String, args: String = "") = "<tool_call>\n{\"name\": \"$name\", \"arguments\": {$args}}\n</tool_call>"
    private fun tap(id: Int) = call("screen_tap", "\"id\": $id")
    private fun finish(answer: String, done: String = "yes") = call("finish", "\"done\": \"$done\", \"answer\": \"$answer\"")

    @Test fun tapsWithoutACardThenReportsWhatItDid() = runTest {
        val app = FakeApp(listOf(input("0"), button("5"))) { nodes = listOf(input(it), button("5")) }
        assertEquals("It shows 5.\nSteps in Calculator: tapped \"5\".", run(app, tap(2), finish("It shows 5.")))
        assertEquals(listOf("tap 5", "home"), app.log)
        assertTrue(cards.isEmpty())
        assertTrue(requests[1].user, requests[1].user.contains("[1] (INPUT) 5"))
    }

    @Test fun aTapThatChangesNothingIsNeverReportedAsDone() = runTest {
        val reply = run(FakeApp(listOf(button("5"))), tap(1), finish("I tapped 5."))
        assertTrue(reply, reply.startsWith("I'm not sure this worked"))
        assertTrue(reply, reply.endsWith("Steps in Calculator: tapped \"5\" (no visible change)."))
    }

    @Test fun stopsAfterThreeTriesThatChangeNothing() = runTest {
        assertTrue(run(FakeApp(listOf(button("5"))), tap(1)).startsWith(ScreenTask.STUCK))
        assertEquals(3, requests.size)
    }

    @Test fun stopsAtFifteenSteps() = runTest {
        var n = 0
        val app = FakeApp(listOf(button("Next"), button("More"))) { nodes = listOf(button("Next"), button("More"), ScreenNode(text = "page ${n++}")) }
        assertTrue(run(app, *Array(20) { tap(1 + it % 2) }).startsWith("I stopped after 15 steps"))
        assertEquals(15, requests.size)
    }

    @Test fun stopsWhenTheSameTapIsRepeated() = runTest {
        var n = 0
        val app = FakeApp(listOf(button("5"))) { nodes = listOf(button("5"), ScreenNode(text = "x".repeat(++n))) }
        assertTrue(run(app, tap(1)).startsWith("I kept repeating"))
        assertEquals(3, n)
    }

    @Test fun riskyTapsAskInNovaFirstAndShowWhatWasTyped() = runTest {
        val app = FakeApp(listOf(input("Message"), button("Send"))) { nodes = listOf(input("Message"), button("Send"), ScreenNode(text = "Sent")) }
        run(app, call("screen_type", "\"id\": 1, \"text\": \"running late\""), tap(2), finish("Sent."))
        assertEquals(listOf("In Calculator: tap \"Send\" (after typing \"running late\")"), cards)
        assertEquals(listOf("type running late", "home", "tap Send", "home"), app.log)
    }

    @Test fun theCardShowsEverythingTyped() = runTest {
        val app = FakeApp(listOf(input("To"), button("Send")))
        run(app, call("screen_type", "\"id\": 1, \"text\": \"Bob\""), call("screen_type", "\"id\": 1, \"text\": \"hi\""), tap(2), finish("Sent."), approve = false)
        assertEquals(listOf("In Calculator: tap \"Send\" (after typing \"Bob\", \"hi\")"), cards)
    }

    @Test fun aFailedTapStaysFailedAfterAScroll() = runTest {
        assertTrue(run(FakeApp(listOf(button("5"))), tap(1), call("screen_scroll", "\"direction\": \"down\""), finish("Done.")).startsWith("I'm not sure this worked"))
    }

    @Test fun somethingThatIsNotAButtonIsRefusedWithoutACard() = runTest {
        val app = FakeApp(listOf(ScreenNode(scrollable = true), ScreenNode(text = "Delete history"), button("5")))
        run(app, tap(1), finish("ok"))
        assertTrue(cards.isEmpty())
        assertEquals(listOf("home"), app.log)
        assertTrue(requests[1].user, requests[1].user.contains("can't be tapped"))
    }

    @Test fun theModelIsToldWhenThereIsMoreAboveAndOnlyOfferedThatWay() = runTest {
        run(FakeApp(listOf(ScreenNode(scrollable = true, moreAbove = true, moreBelow = false), button("About phone"))), finish("ok"))
        assertTrue(requests[0].user, requests[0].user.contains("More items above: scroll up to see them."))
        assertFalse(requests[0].user, requests[0].user.contains("More items below"))
        assertEquals(listOf("up"), requests[0].tools.first { it.name == "screen_scroll" }.params.single().enumValues)
    }

    @Test fun atTheEndOfAListScrollingIsNotOfferedNext() = runTest {
        run(FakeApp(listOf(button("5"))), call("screen_scroll", "\"direction\": \"down\""), finish("5"))
        assertTrue(requests[0].tools.any { it.name == "screen_scroll" })
        assertFalse(requests[1].tools.any { it.name == "screen_scroll" })
    }

    @Test fun anAnswerWithoutAnyActionIsPresentedAsWhatTheScreenShows() = runTest {
        assertEquals("From Calculator's screen: I sent it.\nI didn't change anything in Calculator.", run(FakeApp(listOf(button("5"))), finish("I sent it.")))
    }

    @Test fun aRefusedCardStopsWithoutTapping() = runTest {
        val app = FakeApp(listOf(button("Delete")))
        assertTrue(run(app, tap(1), approve = false).startsWith("You didn't approve"))
        // One Home to show the card; a second one, with NovaAgent already in front, would clear the chat.
        assertEquals(listOf("home"), app.log)
    }

    @Test fun neverTapsWhenAnotherAppOrAnotherPageCameBackAfterTheCard() = runTest {
        val other = FakeApp(listOf(button("Delete")))
        assertTrue(run(other, tap(1), onLaunch = { pkg = "com.other" }).contains("no longer in front"))
        val page = FakeApp(listOf(button("Delete"), ScreenNode(text = "Chat A")))
        assertTrue(run(page, tap(1), onLaunch = { nodes = listOf(button("Delete"), ScreenNode(text = "Chat B")) }).startsWith(ScreenTask.CHANGED))
        assertFalse((other.log + page.log).any { it.startsWith("tap") })
    }

    @Test fun neverTapsADifferentButtonWhenTheScreenChangedBehindTheCard() = runTest {
        val app = FakeApp(listOf(button("Send"), button("Cancel")))
        assertTrue(run(app, tap(1), onLaunch = { nodes = listOf(button("Pay"), button("Cancel")) }).startsWith(ScreenTask.CHANGED))
        assertFalse(app.log.any { it.startsWith("tap") })
    }

    @Test fun unlabelledAndUnreadableButtonsAndRiskyRowsAsk() {
        fun asks(n: ScreenNode) = ScreenTask.needsApproval((ScreenReader.build(PKG, n) as ScreenReading.Outline).lines.first())
        assertTrue(asks(button(null)))
        assertTrue(asks(button("भेजें")))
        assertTrue(asks(ScreenNode(clickable = true, children = listOf(ScreenNode(text = "Delete")))))
        assertFalse(asks(button("÷")))
        assertFalse(asks(button("Display")))
        assertFalse(asks(button("Posts")))
    }

    @Test fun passwordsAndCodesAreHandedToTheUserBeforeTheModelSeesThem() = runTest {
        assertTrue(run(FakeApp(listOf(ScreenNode(password = true, editable = true))), tap(1)).contains("password or code"))
        assertTrue(run(FakeApp(listOf(input("Enter OTP"))), tap(1)).contains("password or code"))
        assertTrue(run(FakeApp(listOf(ScreenNode(text = "Enter the 6-digit code"), input("123"))), tap(1)).contains("password or code"))
        assertTrue(requests.isEmpty())
        // A search box on a page that merely lists passwords is fine.
        assertFalse(run(FakeApp(listOf(input("Search"), button("Passwords and accounts"))), finish("ok")).contains("password or code"))
    }

    private class FakeProgress(val onHandBack: (HandBack) -> Boolean) : ScreenTaskProgress {
        val events = mutableListOf<String>()
        override fun started(app: String) { events += "start $app" }
        override fun step(step: Int, label: String) { events += "step $step $label" }
        override suspend fun handBack(reason: HandBack, timeoutMs: Long): Boolean { events += "hand back $reason"; return onHandBack(reason) }
        override fun ended() { events += "end" }
    }

    private suspend fun runWith(progress: ScreenTaskProgress, app: FakeApp, vararg replies: String): String {
        var i = 0
        return ScreenTask(
            generate = { flow { emit(replies[minOf(i++, replies.size - 1)]) } },
            screen = app,
            apps = { listOf(AppEntry("$PKG/Main#0", "Calculator", PKG, "Main", 0, false)) },
            launch = { app.pkg = PKG },
            options = { com.prajanova.agent.core.LlmOptions(contextTokens = 2048) },
            progress = progress,
        ).run("Calculator", "do it", {}, { true })
    }

    @Test fun aPasswordScreenHandsBackAndContinuesAfterTheUserSignsIn() = runTest {
        val app = FakeApp(listOf(ScreenNode(password = true, editable = true)))
        val progress = FakeProgress { app.nodes = listOf(button("Book")); true }
        val reply = runWith(progress, app, finish("Booked"))
        assertEquals("From Calculator's screen: Booked", reply.lines().first())
        assertEquals(listOf("start Calculator", "hand back SignIn", "end"), progress.events)
    }

    @Test fun stopTaskOnTheHandBackEndsTheTask() = runTest {
        val app = FakeApp(listOf(input("Enter OTP")))
        val progress = FakeProgress { false }
        assertTrue(runWith(progress, app, tap(1)).startsWith("You took over in Calculator"))
        assertEquals(listOf("start Calculator", "hand back Code", "end"), progress.events)
    }

    @Test fun theBarShowsEachStep() = runTest {
        val app = FakeApp(listOf(button("7"))) { nodes = listOf(button("8")) }
        val progress = FakeProgress { true }
        runWith(progress, app, tap(1), finish("ok"))
        assertEquals(listOf("start Calculator", "step 1 Tapping \"7\"…", "end"), progress.events)
    }

    @Test fun handBackReasons() {
        fun reason(vararg nodes: ScreenNode) = ScreenTask.handBackReason(ScreenReader.build(PKG, ScreenNode(children = nodes.toList()), 80) as ScreenReading.Outline)
        assertEquals(HandBack.SignIn, reason(input("Email"), ScreenNode(password = true, editable = true)))
        assertEquals(HandBack.Code, reason(ScreenNode(text = "Enter the 6-digit code"), input("123")))
        assertEquals(HandBack.Payment, reason(input("Card number"), input("CVV")))
        assertEquals(null, reason(input("Search"), button("Passwords and accounts")))
    }

    @Test fun leavingTheAppStopsWithoutPullingTheUserBack() = runTest {
        val app = FakeApp(listOf(button("Next"))) { pkg = "com.other"; nodes = listOf(button("Other")) }
        assertTrue(run(app, tap(1)).contains("no longer in front"))
        assertEquals(listOf("tap Next"), app.log)
    }

    @Test fun leavingWhileTheModelThinksDoesNothingInTheOtherApp() = runTest {
        for (reply in listOf(tap(1), call("screen_scroll", "\"direction\": \"down\""), call("screen_back"), finish("ok"))) {
            val app = FakeApp(listOf(button("Delete")))
            run(app, reply, whileThinking = { pkg = "com.other" })
            assertEquals(reply, emptyList<String>(), app.log)
        }
    }

    @Test fun aButtonThatChangedWhileTheModelThoughtIsNotTapped() = runTest {
        requests.clear()
        val app = FakeApp(listOf(button("Continue")))
        run(app, tap(1), finish("ok"), whileThinking = { if (it == 1) nodes = listOf(button("Pay")) })
        assertFalse(app.log.any { it.startsWith("tap") })
    }

    @Test fun aModelErrorKeepsTheStepsAlreadyDone() = runTest {
        val app = FakeApp(listOf(button("5"))) { nodes = listOf(button("5"), ScreenNode(text = "5!")) }
        val reply = run(app, tap(1), "ERROR")
        assertTrue(reply, reply.startsWith("The phone brain stopped") && reply.contains("tapped \"5\""))
    }

    @Test fun aHugeScreenStillFitsTheWindow() = runTest {
        run(FakeApp((1..80).map { button("item number $it with quite a long label on it") }), finish("ok"))
        assertTrue(requests.single().estimatedPromptTokens() + 128 <= 2048)
    }

    @Test fun inPlaceSkipsHomeAndRelaunchAndChecksEditablesAfterApproval() = runTest {
        var launches = 0
        val app = FakeApp(listOf(input("hi"), button("Send"), ScreenNode(text = "14:22"))) {
            nodes = listOf(input("hi"), button("Send"), ScreenNode(text = "Sent"))
        }
        val target = AppEntry("$PKG/Main#0", "Chat", PKG, "Main", 0, false)
        var i = 0
        val replies = listOf(tap(2), finish("Sent."))
        val task = ScreenTask(
            generate = { r -> requests += r; flow { emit(replies[minOf(i++, replies.size - 1)]) } },
            screen = app,
            apps = { listOf(target) },
            launch = { launches++ },
            options = { com.prajanova.agent.core.LlmOptions(contextTokens = 2048) },
        )
        val okReply = task.run(target, "send", {}, {
            app.nodes = listOf(input("hi"), button("Send"), ScreenNode(text = "14:23"))
            true
        }, inPlace = true)
        assertTrue(okReply, okReply.startsWith("Sent."))
        assertEquals(0, launches)
        assertEquals(listOf("tap Send"), app.log)

        i = 0
        app.log.clear()
        app.nodes = listOf(input("hi"), button("Send"))
        val changedReply = task.run(target, "send", {}, {
            app.nodes = listOf(input("edited"), button("Send"))
            true
        }, inPlace = true)
        assertTrue(changedReply, changedReply.startsWith(ScreenTask.CHANGED))
        assertEquals(emptyList<String>(), app.log)
    }

    private companion object { const val PKG = "com.example.calc" }
}
