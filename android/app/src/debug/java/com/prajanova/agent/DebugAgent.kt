package com.prajanova.agent

import com.prajanova.agent.agent.ChatTurn
import com.prajanova.agent.agent.TurnEngine
import com.prajanova.agent.agent.TurnEvent
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow

/** Debug builds built with `-PfakeAgent` use [FakeAgentEngine]; otherwise the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = if (BuildConfig.FAKE_AGENT) FakeAgentEngine() else null
}

/**
 * Scripted engine for screenshots, no model needed. Input with "long" streams a long reply, "fail"
 * fails mid-stream, anything else streams a short reply naming a file (shown as a file card).
 */
private class FakeAgentEngine : TurnEngine {
    private val cancelled = ConcurrentHashMap.newKeySet<Long>()

    override fun run(turnId: Long, input: String, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
        cancelled.remove(turnId)
        val lower = input.lowercase()
        when {
            "long" in lower -> {
                val para = "This is a long streamed reply that keeps growing so the thread has to follow it down. "
                if (!stream(turnId, para.repeat(12).trim())) return@channelFlow
                send(TurnEvent.Done)
            }
            "fail" in lower -> {
                if (!stream(turnId, "Reading your notes and ")) return@channelFlow
                send(TurnEvent.Failed("The phone brain failed.", retryable = true))
            }
            else -> {
                send(TurnEvent.Status("Thinking…"))
                if (!pause(turnId, 600)) return@channelFlow
                val reply = "Your latest invoice is /sdcard/Download/invoice.pdf from Dec 2 for 1,240 rupees. It is due on Dec 20."
                if (!stream(turnId, reply)) return@channelFlow
                send(TurnEvent.Done)
            }
        }
    }

    /** Streams [text] word by word; false (after Stopped + Done) if the turn was cancelled. */
    private suspend fun ProducerScope<TurnEvent>.stream(turnId: Long, text: String): Boolean {
        for (word in text.split(" ")) {
            if (!pause(turnId, 90)) return false
            send(TurnEvent.TextDelta("$word "))
        }
        return true
    }

    private suspend fun ProducerScope<TurnEvent>.pause(turnId: Long, ms: Long): Boolean {
        delay(ms)
        return !stopped(turnId)
    }

    private suspend fun ProducerScope<TurnEvent>.stopped(turnId: Long): Boolean {
        if (turnId !in cancelled) return false
        send(TurnEvent.Status("Stopped"))
        send(TurnEvent.Done)
        return true
    }

    override suspend fun cancel(turnId: Long) {
        cancelled += turnId
    }
}
