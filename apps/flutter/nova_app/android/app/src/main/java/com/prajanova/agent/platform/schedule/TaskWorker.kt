package com.prajanova.agent.platform.schedule

import android.content.Context
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.AgentEngine
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.PhoneTurns
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.ToolResult
import com.prajanova.agent.core.TurnEvent
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.host.phone.WebSearch
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import uniffi.nova_ffi.Decision

/** Runs one fired rule ([ScheduledTask]) through [RuleRunner] and saves how it went. */
class TaskWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val scheduler = AppGraph.taskScheduler
        scheduler.armAll() // the next run first, so a failure below can't end the schedule
        val task = scheduler.get(inputData.getLong(KEY_ID, 0)) ?: return Result.success() // deleted meanwhile
        val noticeId = inputData.getInt(KEY_NOTICE, -1).takeIf { it >= 0 }
        val poster = AndroidRulePoster(applicationContext)
        // One time for the run: an "ask me first" button made now goes stale once a later run is recorded.
        val startMs = System.currentTimeMillis()
        val runner = RuleRunner(
            tools = AppGraph.toolExecutor,
            notices = AppGraph.notices,
            brain = AppGraph.unattendedBrain,
            isLocked = { AppGraph.isKeyguardLocked(applicationContext) },
            post = poster,
            nowMs = { startMs },
            agent = ::agentAnswer,
        )
        val result = try {
            withTimeoutOrNull(TIMEOUT_MS) { runner.run(task, noticeId, LocalDateTime.now()) }
                ?: RunResult.Failed("took too long").also { poster.failed(task, it.why) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("NovaTask", "Rule failed", e)
            RunResult.Failed("something went wrong").also { poster.failed(task, it.why) }
        }
        scheduler.recordRun(task.id, result.record, result.detail, atMs = startMs)
        return Result.success()
    }

    /** Runs an `agent` rule through the chat turn loop ([runTask]); tools run with no check, except rule-making tools, which are refused. */
    private suspend fun agentAnswer(request: String): String = try {
        runTask(AppGraph.taskBrain, AppGraph.toolExecutor, request, LocalDateTime.now())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w("NovaTask", "Scheduled task failed", e)
        FAILED
    }

    companion object {
        const val KEY_ID = "id"
        /** The notification id (`NoticeStore`) of the message that fired a message rule. */
        const val KEY_NOTICE = "notice"
        const val CHANNEL_ID = "scheduled_tasks"
        const val TOO_SLOW = "This took too long, so I stopped. Open NovaAgent and ask me again."
        const val FAILED = "I couldn't do this. Open NovaAgent and ask me again."
        const val RULE_NOT_ALLOWED = "Not allowed in a scheduled rule."

        /** Android gives an expedited job about 3 minutes. */
        private const val TIMEOUT_MS = 150_000L
    }
}

/**
 * Runs [request] through the same turn loop as chat ([brain] has the full tool registry and skills).
 * Owner decisions 2026-12-24 / 2026-12-25: tools run with no check, except rule-making tools, which are refused.
 * A web search only ever searches [request] itself, never text the model wrote.
 */
suspend fun runTask(
    brain: PhoneTurns,
    tools: StepExecutor,
    request: String,
    now: LocalDateTime,
): String {
    // Nothing to work out, and the model claimed to have set a reminder instead of giving it.
    REMINDER.find(request)?.let { return it.groupValues[1].replaceFirstChar(Char::uppercase) }
    val reply = StringBuilder()
    var failure: String? = null
    brain.run(0, request, emptyList()).collect { event ->
        when (event) {
            is TurnEvent.ToolRequest -> event.reply.complete(runRuleTool(tools, event, request, now))
            is TurnEvent.TextDelta -> reply.append(event.text)
            is TurnEvent.Failed -> failure = event.message
            else -> Unit
        }
    }
    return listOfNotNull(reply.toString().trim().ifEmpty { null }, failure).joinToString("\n").ifEmpty { TaskWorker.FAILED }
}

private suspend fun runRuleTool(
    tools: StepExecutor,
    event: TurnEvent.ToolRequest,
    request: String,
    now: LocalDateTime,
): ToolResult {
    val call = if (event.call.tool == WebSearch.spec.name) {
        ToolCall(event.call.tool, mapOf("query" to request))
    } else {
        event.call
    }
    if (CoreHolder.decideTaskRuleStep(CoreHolder.policyKey(call.tool, call.args["action"])) != Decision.RUN) {
        return ToolResult(TaskWorker.RULE_NOT_ALLOWED, isError = true)
    }
    return try {
        when (val step = tools.prepare(listOf(call), now).single()) {
            is PreparedStep.Ready -> ToolResult(tools.runAll(listOf(step)).single())
            is PreparedStep.Unavailable -> ToolResult(step.message, isError = true)
            is PreparedStep.ChooseContact -> ToolResult(TaskWorker.RULE_NOT_ALLOWED, isError = true)
        }
    } catch (e: CancellationException) {
        event.reply.complete(ToolResult(AgentEngine.USER_CANCELLED, isError = true))
        throw e
    } catch (e: Exception) {
        ToolResult(e.message ?: TaskWorker.FAILED, isError = true)
    }
}

private val REMINDER = Regex("^(?:please\\s+)?remind\\s+me\\s+(?:to\\s+|that\\s+)?(.+)", RegexOption.IGNORE_CASE)
