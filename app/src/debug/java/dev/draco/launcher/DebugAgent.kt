package dev.draco.launcher

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.PolicyDecision
import dev.draco.launcher.agent.TurnEngine
import dev.draco.launcher.agent.TurnEvent
import dev.draco.launcher.agent.acp.AcpEvent
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.agent.acp.PermissionOption
import dev.draco.launcher.settings.Brain
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Debug builds built with `-PfakeAgent` use [FakeAgentEngine]; otherwise the real engine. */
internal object DebugAgent {
    fun engine(): TurnEngine? = if (BuildConfig.FAKE_AGENT) FakeAgentEngine() else null
}

/**
 * Scripted agent for screenshots, no Termux needed. Input with "rm" asks a risky permission,
 * "pdf"/"perm" asks an always-allowable one, "long" streams a long reply, "fail" fails mid-stream,
 * anything else streams a short reply with progress rows.
 */
private class FakeAgentEngine : TurnEngine {
    private val waiting = ConcurrentHashMap<Long, CompletableDeferred<String?>>()
    private val cancelled = ConcurrentHashMap.newKeySet<Long>()

    override fun run(turnId: Long, input: String, brain: Brain, history: List<ChatTurn>): Flow<TurnEvent> = channelFlow {
        cancelled.remove(turnId)
        val lower = input.lowercase()
        send(TurnEvent.Thought("The user wants: $input. I'll look on the phone first."))
        when {
            "rm" in lower -> askThenReply(turnId, "rm -rf /sdcard/Download/old", PolicyDecision.AlwaysAsk, "Cleaned up 14 old files.")
            "pdf" in lower || "perm" in lower ->
                askThenReply(turnId, "ls /sdcard/Download", PolicyDecision.Ask("prog:ls"), "You have 3 PDFs in Downloads.")
            "long" in lower -> {
                val para = "This is a long streamed reply that keeps growing so the thread has to follow it down. "
                if (!stream(turnId, para.repeat(12).trim())) return@channelFlow
                send(TurnEvent.Done)
            }
            "fail" in lower -> {
                if (!stream(turnId, "Reading your notes and ")) return@channelFlow
                send(TurnEvent.Failed("agy stopped unexpectedly", retryable = true))
            }
            else -> {
                send(TurnEvent.Progress("p1", "Searching Downloads", "in_progress"))
                if (!pause(turnId, 600)) return@channelFlow
                send(TurnEvent.Progress("p1", "Searching Downloads", "completed"))
                send(TurnEvent.Progress("p2", "Reading invoice.pdf", "in_progress"))
                if (!stream(turnId, "Your latest invoice is from Dec 2 for 1,240 rupees. It is due on Dec 20.")) return@channelFlow
                send(TurnEvent.Progress("p2", "Reading invoice.pdf", "completed"))
                send(TurnEvent.Media(ContentBlock.ResourceLink("file:///sdcard/Download/invoice.pdf", "invoice.pdf")))
                send(TurnEvent.Done)
            }
        }
    }

    private suspend fun ProducerScope<TurnEvent>.askThenReply(
        turnId: Long,
        command: String,
        decision: PolicyDecision,
        reply: String,
    ) {
        send(TurnEvent.Progress("p1", "Checking Downloads", "in_progress"))
        if (!pause(turnId, 500)) return
        val answer = CompletableDeferred<String?>().also { waiting[turnId] = it }
        send(TurnEvent.Permission(request(command), decision))
        val option = answer.await()
        waiting.remove(turnId)
        if (stopped(turnId)) return
        if (option == null || option == "deny") {
            send(TurnEvent.Progress("p1", "Checking Downloads", "failed"))
            if (stream(turnId, "Okay, I won't run that.")) send(TurnEvent.Done)
            return
        }
        send(TurnEvent.Progress("p1", "Checking Downloads", "completed"))
        if (!stream(turnId, reply)) return
        send(TurnEvent.Done)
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

    override suspend fun answerPermission(
        turnId: Long,
        req: AcpEvent.PermissionRequest,
        optionId: String?,
        rememberKey: String?,
    ) {
        waiting[turnId]?.complete(optionId)
    }

    override suspend fun cancel(turnId: Long) {
        cancelled += turnId
        waiting[turnId]?.complete(null)
    }

    private fun request(command: String) = AcpEvent.PermissionRequest(
        requestId = JsonPrimitive(1),
        toolCall = AcpEvent.ToolCall(
            id = "tc1",
            title = "phone_shell",
            kind = "execute",
            status = "pending",
            rawInput = buildJsonObject { put("command", command) },
        ),
        options = listOf(
            PermissionOption("allow", "Allow", "allow_once"),
            PermissionOption("always", "Always allow", "allow_always"),
            PermissionOption("deny", "Deny", "reject_once"),
        ),
    )
}
