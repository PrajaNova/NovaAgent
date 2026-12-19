package com.prajanova.agent.ui.chat

import com.prajanova.agent.core.AgentOutcome
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.host.phone.gateSharedFile
import com.prajanova.agent.host.phone.sharedRoot
import com.prajanova.agent.voice.PERMISSION_ARM_MS
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.TurnSource

/**
 * Approval cards: shows a turn's tool requests one card at a time (the rest wait in a queue), acts on a card's
 * tap once its guard has passed, and turns prepared steps into Confirm, ChooseContact or NeedsPermission cards.
 */
internal class ToolCardQueue(
    private val vm: ChatViewModel,
    private val chat: ChatThread,
    private val toolExecutor: StepExecutor,
    private val clock: () -> LocalDateTime,
    private val io: CoroutineDispatcher,
    private val uptimeMs: () -> Long,
    private val scope: CoroutineScope,
) {
    private class PendingTool(
        val call: ToolCall,
        val reply: CompletableDeferred<ToolResult>,
        var onReplyDispose: DisposableHandle? = null,
        val requireConfirm: Boolean = false,
        val accepted: CompletableDeferred<Unit>? = null,
        val decidedByCore: Boolean = false,
    )

    private val toolQueues = mutableMapOf<Long, ArrayDeque<PendingTool>>()
    private val activeTools = mutableMapOf<Long, PendingTool>()
    private val toolJobs = mutableMapOf<Long, Job>()
    private var cardSeq = 0L
    private var permissionRequestSeq = 0L

    fun onConfirm(turnId: Long) {
        val l = chat.local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val confirm = card.toolCard as? AgentCard.Confirm ?: return
            if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            chat.updateStream(turnId) { it.copy(toolCard = null) }
            pending.accepted?.complete(Unit)
            launchToolJob(turnId, card.input, pending) {
                if (pending.reply.isCompleted || !chat.isStreamOrWorking(turnId)) {
                    finishActiveTool(turnId, card.input)
                    return@launchToolJob
                }
                val text = runToolSteps(confirm.steps, fallback = confirm.lines.joinToString("\n"))
                completeActiveTool(turnId, card.input, pending, ToolResult(text, isError = false))
            }
            return
        }
        val confirm = card as? AgentCard.Confirm ?: return
        if (uptimeMs() - confirm.shownAtMs < PERMISSION_ARM_MS) return
        vm.supersedeInFlight()
        chat.setAgentCard(turnId, AgentCard.Working(ChatViewModel.WORKING_TEXT), actionable = turnId)
        vm.launchTurnJob(turnId) {
            val texts = toolExecutor.runAll(confirm.steps)
            val done = AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
            vm.finishTurn(turnId, done)
        }
    }

    fun onPickContact(turnId: Long, option: ContactOption) {
        val l = chat.local.value
        if (l.actionableTurnId != turnId) return
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val choose = card.toolCard as? AgentCard.ChooseContact ?: return
            if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            chat.updateStream(turnId) { it.copy(toolCard = null) }
            launchToolJob(turnId, card.input, pending) {
                val chosen = toolExecutor.prepareChosen(choose.call, option)
                if (pending.reply.isCompleted || !chat.isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, card.input, pending, ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
                    return@launchToolJob
                }
                resolveToolStep(turnId, card.input, pending, chosen)
            }
            return
        }
        val choose = card as? AgentCard.ChooseContact ?: return
        if (uptimeMs() - choose.shownAtMs < PERMISSION_ARM_MS) return
        vm.supersedeInFlight()
        chat.setAgentCard(turnId, AgentCard.Working(ChatViewModel.WORKING_TEXT), actionable = turnId)
        vm.launchTurnJob(turnId) {
            val chosenStep = toolExecutor.prepareChosen(choose.call, option)
            val cardOut = resolveSteps(choose.input, choose.ready + chosenStep + choose.remaining, choose.cancelPrimary)
            vm.finishTurn(turnId, cardOut)
        }
    }

    fun onPermissionResult(turnId: Long, granted: Boolean) {
        val l = chat.local.value
        if (l.actionableTurnId != turnId) return
        val thread = l.thread
        val idx = findAgentIndex(thread, turnId)
        val card = (thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (!card.running) return
            val perm = card.toolCard as? AgentCard.NeedsPermission ?: return
            val pending = activeTools[turnId] ?: return
            if (pending.reply.isCompleted) {
                finishActiveTool(turnId, card.input)
                return
            }
            chat.updateStream(turnId) { it.copy(toolCard = null) }
            if (!granted) {
                completeActiveTool(turnId, card.input, pending, ToolResult(perm.message, isError = true))
                return
            }
            launchToolJob(turnId, card.input, pending) {
                val step = prepareToolCall(pending.call)
                if (pending.reply.isCompleted || !chat.isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, card.input, pending, ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
                    return@launchToolJob
                }
                resolveToolStep(turnId, card.input, pending, step)
            }
            return
        }
        val perm = card as? AgentCard.NeedsPermission ?: return
        if (!granted) {
            vm.finishTurn(turnId, AgentCard.Fallback(perm.message, perm.input))
            return
        }
        val historyEnd = if (idx > 0 && thread[idx - 1] is ThreadItem.UserMsg) idx - 1 else idx
        val history = historyFrom(thread.subList(0, historyEnd))
        vm.supersedeInFlight()
        chat.setAgentCard(turnId, AgentCard.Working(ChatViewModel.THINKING_TEXT), actionable = turnId)
        vm.runTurn(turnId, perm.input, history)
    }

    /** Cancel on a pending card, or Stop on a running streamed turn. Only that turn is touched. */
    fun onCancelCard(turnId: Long) {
        val l = chat.local.value
        val idx = findAgentIndex(l.thread, turnId)
        val card = (l.thread.getOrNull(idx) as? ThreadItem.AgentItem)?.card ?: return
        if (card is AgentCard.Stream) {
            if (card.toolCard != null) {
                if (l.actionableTurnId != turnId) return
                if (uptimeMs() - card.toolCardShownAtMs < PERMISSION_ARM_MS) return
                toolJobs.remove(turnId)?.cancel()
                activeTools.remove(turnId)?.let {
                    it.onReplyDispose?.dispose()
                    it.reply.complete(ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
                }
                chat.updateStream(turnId) { it.copy(toolCard = null) }
                advanceAfterTool(turnId, card.input)
            } else if (card.running) {
                vm.stopTurns(listOf(turnId))
            }
            return
        }
        if (l.actionableTurnId != turnId) return
        if (!card.isPending() && card !is AgentCard.Working) return
        val shownAt = when (card) {
            is AgentCard.Confirm -> card.shownAtMs
            is AgentCard.ChooseContact -> card.shownAtMs
            is AgentCard.NeedsPermission -> card.shownAtMs
            else -> null
        }
        if (shownAt != null && uptimeMs() - shownAt < PERMISSION_ARM_MS) return
        vm.stopWork(turnId)
        vm.finishTurn(turnId, AgentCard.Status(ChatViewModel.CANCELLED_TEXT))
    }

    private fun processNextTool(turnId: Long, input: String) {
        if (activeTools.containsKey(turnId)) return
        val queue = toolQueues[turnId] ?: return
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (next.reply.isCompleted) {
                next.onReplyDispose?.dispose()
                next.onReplyDispose = null
                continue
            }
            activeTools[turnId] = next
            updateToolQueueCount(turnId)
            if (next.call.tool == "make_tasks") {
                showMakeTasksCard(turnId, input, next)
                return
            }
            launchToolJob(turnId, input, next) {
                val step = prepareToolCall(next.call)
                if (next.reply.isCompleted || !chat.isStreamOrWorking(turnId)) {
                    completeActiveTool(turnId, input, next, ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
                    return@launchToolJob
                }
                resolveToolStep(turnId, input, next, step)
            }
            return
        }
        toolQueues.remove(turnId)
    }

    private fun showMakeTasksCard(turnId: Long, input: String, pending: PendingTool) {
        val tasks = parseMakeTasks(pending.call.args["tasks"].orEmpty())
        if (tasks.isEmpty()) {
            completeActiveTool(turnId, input, pending, ToolResult("Approved", isError = false))
            return
        }
        val step = PreparedStep.Ready("Approved", needsConfirm = true) { "Approved" }
        showToolCard(
            turnId,
            input,
            AgentCard.Confirm(
                lines = tasks,
                steps = listOf(step),
                cancelPrimary = false,
                voiceConfirmable = false,
                id = ++cardSeq,
                title = "Run these tasks?",
                allowAlways = true,
            ),
        )
    }

    private fun parseMakeTasks(raw: String): List<String> {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        return runCatching {
            val arr = org.json.JSONArray(trimmed)
            (0 until arr.length()).mapNotNull { idx ->
                arr.optString(idx).trim().takeIf { it.isNotEmpty() }
            }
        }.getOrElse {
            trimmed.split('\n', ';').map { it.trim() }.filter { it.isNotEmpty() }
        }
    }

    private suspend fun prepareToolCall(call: ToolCall): PreparedStep =
        toolExecutor.prepare(listOf(call), clock()).firstOrNull() ?: PreparedStep.Unavailable("Can't do that")

    private suspend fun resolveToolStep(
        turnId: Long,
        input: String,
        pending: PendingTool,
        step: PreparedStep,
    ) {
        when (step) {
            is PreparedStep.Unavailable -> {
                if (step.permission != null) {
                    val perm = AgentCard.NeedsPermission(
                        permission = step.permission,
                        message = step.message,
                        input = input,
                        requestSeq = ++permissionRequestSeq,
                    )
                    showToolCard(turnId, input, perm)
                } else {
                    completeActiveTool(turnId, input, pending, ToolResult(step.message, isError = true))
                }
            }
            is PreparedStep.ChooseContact -> {
                showToolCard(turnId, input, AgentCard.ChooseContact(step.call, step.options, input = input))
            }
            is PreparedStep.Ready -> {
                // A phone-brain call was already decided by nova-policy (an approved task list may run use_app unasked).
                val cancelPrimary = if (pending.decidedByCore) {
                    pending.requireConfirm
                } else {
                    CoreHolder.requiresConfirm(pending.call.tool, source = TurnSource.LOCAL) || pending.requireConfirm
                }
                val needsConfirm = if (pending.decidedByCore) pending.requireConfirm else step.needsConfirm || cancelPrimary
                if (needsConfirm) {
                    showToolCard(
                        turnId,
                        input,
                        AgentCard.Confirm(
                            listOf(step.description),
                            listOf(step),
                            cancelPrimary = cancelPrimary,
                            // Always-confirm and phone-brain-forced (requireConfirm) cards need a tap, never a spoken yes.
                            voiceConfirmable = !cancelPrimary,
                            id = ++cardSeq,
                        ),
                    )
                } else if (pending.reply.isCompleted) {
                    finishActiveTool(turnId, input)
                } else {
                    val text = runToolSteps(listOf(step), fallback = step.description)
                    if (pending.call.tool == "find_files") attachFileCards(turnId, input, text)
                    completeActiveTool(turnId, input, pending, ToolResult(text, isError = false))
                }
            }
        }
    }

    /** Shared-storage paths in a find_files result show as file cards on the turn (Android/ excluded). */
    private suspend fun attachFileCards(turnId: Long, input: String, text: String) {
        val files = withContext(io) {
            val root = sharedRoot()
            extractFileCardsFromText(text).filter { gateSharedFile(it.path, root) != null }
        }
        if (files.isEmpty()) return
        chat.updateStream(turnId, input) { s ->
            val have = s.media.mapNotNull { (it as? ChatMedia.File)?.model?.path?.let(::normalizedPathKey) }.toSet()
            s.copy(media = s.media + files.filter { normalizedPathKey(it.path) !in have }.map { ChatMedia.File(it) })
        }
    }

    private fun showToolCard(turnId: Long, input: String, card: AgentCard) {
        val queued = toolQueues[turnId]?.size ?: 0
        chat.updateStream(turnId, input) { it.copy(toolCard = card, queuedTools = queued) }
        chat.setActionable(turnId)
    }

    private fun updateToolQueueCount(turnId: Long) {
        val queued = toolQueues[turnId]?.size ?: 0
        if (chat.streamCard(turnId) != null) {
            chat.updateStream(turnId) { it.copy(queuedTools = queued) }
        }
    }

    private suspend fun runToolSteps(steps: List<PreparedStep.Ready>, fallback: String): String {
        val texts = toolExecutor.runAll(steps)
        return texts.filter { it.isNotBlank() }.joinToString("\n").ifBlank { fallback }
    }

    private fun launchToolJob(
        turnId: Long,
        input: String,
        pending: PendingTool,
        block: suspend () -> Unit,
    ) {
        toolJobs.remove(turnId)?.cancel()
        toolJobs[turnId] = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                pending.onReplyDispose?.dispose()
                pending.onReplyDispose = null
                pending.reply.complete(ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
                throw e
            } catch (_: Throwable) {
                completeActiveTool(turnId, input, pending, ToolResult(ChatViewModel.TOOL_FAILED_TEXT, isError = true))
            }
        }
    }

    private fun completeActiveTool(
        turnId: Long,
        input: String,
        pending: PendingTool,
        result: ToolResult,
    ) {
        pending.onReplyDispose?.dispose()
        pending.onReplyDispose = null
        pending.reply.complete(result)
        if (activeTools[turnId] === pending) {
            finishActiveTool(turnId, input)
        }
    }

    private fun finishActiveTool(turnId: Long, input: String) {
        activeTools.remove(turnId)?.let {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
        }
        chat.updateStream(turnId) { it.copy(toolCard = null) }
        advanceAfterTool(turnId, input)
    }

    private fun advanceAfterTool(turnId: Long, input: String) {
        updateToolQueueCount(turnId)
        if (!toolQueues[turnId].isNullOrEmpty()) {
            processNextTool(turnId, input)
            return
        }
        chat.clearActionable(turnId)
    }

    fun cancelTurnTools(turnId: Long) {
        toolJobs.remove(turnId)?.cancel()
        activeTools.remove(turnId)?.let {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
            it.reply.complete(ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
        }
        toolQueues.remove(turnId)?.forEach {
            it.onReplyDispose?.dispose()
            it.onReplyDispose = null
            it.reply.complete(ToolResult(ChatViewModel.USER_CANCELLED, isError = true))
        }
    }

    suspend fun resolveOutcome(input: String, outcome: AgentOutcome): AgentCard = when (outcome) {
        is AgentOutcome.Answer -> AgentCard.Answer(outcome.text, outcome.source, input)
        is AgentOutcome.Failure -> AgentCard.Fallback(outcome.message, input)
        is AgentOutcome.Actions -> resolveSteps(
            input,
            toolExecutor.prepare(outcome.calls, clock()),
            cancelPrimary = outcome.calls.any { CoreHolder.requiresConfirm(it.tool, source = TurnSource.LOCAL) },
        )
    }

    private suspend fun resolveSteps(
        input: String,
        steps: List<PreparedStep>,
        cancelPrimary: Boolean = false,
    ): AgentCard {
        val unavailPerm = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull { it.permission != null }
        if (unavailPerm != null) {
            return AgentCard.NeedsPermission(
                permission = unavailPerm.permission!!,
                message = unavailPerm.message,
                input = input,
                requestSeq = ++permissionRequestSeq,
            )
        }
        val unavailOther = steps.filterIsInstance<PreparedStep.Unavailable>().firstOrNull()
        if (unavailOther != null) {
            return AgentCard.Fallback(unavailOther.message, input)
        }
        val chooseIdx = steps.indexOfFirst { it is PreparedStep.ChooseContact }
        if (chooseIdx >= 0) {
            val choose = steps[chooseIdx] as PreparedStep.ChooseContact
            val ready = steps.take(chooseIdx).filterIsInstance<PreparedStep.Ready>()
            val remaining = steps.drop(chooseIdx + 1)
            return AgentCard.ChooseContact(
                choose.call,
                choose.options,
                ready,
                remaining,
                input,
                cancelPrimary = cancelPrimary || CoreHolder.requiresConfirm(choose.call.tool, source = TurnSource.LOCAL),
            )
        }
        val ready = steps.filterIsInstance<PreparedStep.Ready>()
        if (cancelPrimary || ready.any { it.needsConfirm }) {
            return AgentCard.Confirm(ready.map { it.description }, ready, cancelPrimary = cancelPrimary, id = ++cardSeq)
        }
        val texts = toolExecutor.runAll(ready)
        return AgentCard.Done(texts.filter { it.isNotBlank() }.joinToString("\n"))
    }

    fun onToolRequest(turnId: Long, input: String, ev: TurnEvent.ToolRequest) {
        val pending = PendingTool(ev.call, ev.reply, requireConfirm = ev.requireConfirm, accepted = ev.accepted, decidedByCore = ev.decidedByCore)
        pending.onReplyDispose = ev.reply.invokeOnCompletion {
            scope.launch {
                if (activeTools[turnId] === pending) {
                    toolJobs.remove(turnId)?.cancel()
                    finishActiveTool(turnId, input)
                } else if (toolQueues[turnId]?.remove(pending) == true) {
                    if (toolQueues[turnId]?.isEmpty() == true) toolQueues.remove(turnId)
                    updateToolQueueCount(turnId)
                }
            }
        }
        toolQueues.getOrPut(turnId) { ArrayDeque() }.addLast(pending)
        if (activeTools.containsKey(turnId)) {
            updateToolQueueCount(turnId)
        } else {
            processNextTool(turnId, input)
        }
    }

    fun cancelAll() {
        for (turnId in (activeTools.keys + toolQueues.keys + toolJobs.keys).toSet()) {
            cancelTurnTools(turnId)
        }
    }
}
