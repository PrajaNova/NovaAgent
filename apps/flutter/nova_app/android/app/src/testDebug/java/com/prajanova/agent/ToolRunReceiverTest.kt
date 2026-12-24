package com.prajanova.agent

import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import java.time.LocalDateTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ToolRunReceiverTest {
    @Test fun refusesActionsThatAskFirst() = runTest {
        var prepared = false
        var ran = false
        val fakeExecutor = object : StepExecutor {
            override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> {
                prepared = true
                return listOf(PreparedStep.Ready("nope") { "ran" })
            }

            override suspend fun runAll(steps: List<PreparedStep.Ready>): List<String> {
                ran = true
                return listOf("ran")
            }

            override fun prepareChosen(call: ToolCall, option: ContactOption): PreparedStep =
                error("unused")
        }

        val messageResult = runToolIfAllowed(
            ToolCall("message", mapOf("who" to "Test Friend", "text" to "hi")),
            fakeExecutor,
        )
        assertEquals("NovaTool refused: asks first", messageResult)
        assertFalse(prepared)
        assertFalse(ran)

        val replyResult = runToolIfAllowed(
            ToolCall("notifications", mapOf("action" to "reply", "who" to "SMS", "text" to "hi")),
            fakeExecutor,
        )
        assertEquals("NovaTool refused: asks first", replyResult)
        assertFalse(prepared)
        assertFalse(ran)

        val noActionResult = runToolIfAllowed(
            ToolCall("whatsapp", emptyMap()),
            fakeExecutor,
        )
        assertEquals("NovaTool refused: asks first", noActionResult)
        assertFalse(prepared)
        assertFalse(ran)
    }
}
