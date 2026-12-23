package com.prajanova.agent.platform.schedule

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.MainActivity
import com.prajanova.agent.R
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.PhoneTurns
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnEvent
import uniffi.nova_ffi.TurnSource
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.host.phone.ToolTexts
import com.prajanova.agent.host.phone.DeviceInfoTool
import com.prajanova.agent.host.phone.ListNotes
import com.prajanova.agent.host.phone.ReadCalendar
import com.prajanova.agent.host.apptools.notifications.NotificationsTool
import com.prajanova.agent.host.phone.WebSearch
import com.prajanova.agent.core.sanitizeMarkup
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import com.prajanova.agent.core.ScheduledTask
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

    /** Today's read-only unattended run, as the answer text (failures are texts too). */
    private suspend fun agentAnswer(request: String): String = try {
        runUnattended(
            AppGraph.unattendedBrain,
            AppGraph.toolExecutor,
            request,
            LocalDateTime.now(),
            route = { req -> CoreHolder.searchTools(req, AppGraph.toolRegistry.specs, AppGraph.skills.skills) },
        )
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
        const val NO_SEARCH = "The web search found nothing this time. Check the internet connection, or ask me again in NovaAgent."
        const val FAILED = "I couldn't do this. Open NovaAgent and ask me again."

        /** Android gives an expedited job about 3 minutes. */
        private const val TIMEOUT_MS = 150_000L
    }
}

/**
 * Runs [request] with nobody watching and returns the text to show. Code reads what the request is about and [brain],
 * which has no tools, only writes the answer: a small model asked to call four tools in a row described doing it instead,
 * and messages or web text that try to steer the model find nothing it could do.
 */
suspend fun runUnattended(
    brain: PhoneTurns,
    tools: StepExecutor,
    request: String,
    now: LocalDateTime,
    route: suspend (String) -> List<String> = { emptyList() },
    requiresConfirm: (String) -> Boolean = { CoreHolder.requiresConfirm(it, source = TurnSource.TASK) },
): String {
    // Nothing to work out, and the model claimed to have set a reminder instead of giving it.
    REMINDER.find(request)?.let { return it.groupValues[1].replaceFirstChar(Char::uppercase) }
    suspend fun read(call: ToolCall): String? = when (val step = tools.prepare(listOf(call), now).single()) {
        is PreparedStep.Ready -> if (requiresConfirm(CoreHolder.policyKey(call.tool, call.args["action"]))) null else tools.runAll(listOf(step)).single()
        is PreparedStep.Unavailable -> step.message
        is PreparedStep.ChooseContact -> null
    }
    val reads = readsFor(request, route(request))
    val found = reads.map { call ->
        var text = read(call)
        // A failed search also reads as "no results", and nobody is there to ask again: try once more, then say so.
        if (text == ToolTexts.NO_RESULTS) {
            delay(SEARCH_RETRY_MS)
            text = read(call)
            if (text == ToolTexts.NO_RESULTS && reads.size == 1) return TaskWorker.NO_SEARCH
        }
        "${call.tool}:\n${sanitizeMarkup(text.orEmpty()).take(MAX_READ_CHARS)}"
    }
    val input = if (found.isEmpty()) CoreHolder.promptsTaskInputPlain(request) else
        CoreHolder.promptsTaskInputWithReads(request, found.joinToString("\n\n"))
    val reply = StringBuilder()
    var failure: String? = null
    brain.run(0, input, emptyList()).collect { event ->
        if (event is TurnEvent.TextDelta) reply.append(event.text)
        if (event is TurnEvent.Failed) failure = event.message
    }
    return listOfNotNull(reply.toString().trim().ifEmpty { null }, failure).joinToString("\n").ifEmpty { TaskWorker.FAILED }
}

private const val MAX_READ_CHARS = 800
private const val SEARCH_RETRY_MS = 5_000L
private val REMINDER = Regex("^(?:please\\s+)?remind\\s+me\\s+(?:to\\s+|that\\s+)?(.+)", RegexOption.IGNORE_CASE)
private val MAIL = Regex("\\b(e-?mails?|g?mail|inbox)\\b", RegexOption.IGNORE_CASE)
private val BRIEFING = Regex("\\b(briefing|brief me)\\b", RegexOption.IGNORE_CASE)

/** What to read for [request] given the router's [routes]. Only tools that read; the one thing that leaves the phone is the user's own words, as a web search. */
internal fun readsFor(request: String, routes: List<String> = emptyList()): List<ToolCall> {
    val briefing = BRIEFING.containsMatchIn(request)
    val ids = routes.map { it.lowercase() }.toSet()
    val range = listOf("tomorrow", "week").firstOrNull { Regex("\\b$it\\b", RegexOption.IGNORE_CASE).containsMatchIn(request) } ?: "today"
    return buildList {
        if (briefing || "calendar" in ids || "read_calendar" in ids) add(ToolCall(ReadCalendar.spec.name, mapOf("range" to range)))
        if (briefing || "notes" in ids || "list_notes" in ids) add(ToolCall(ListNotes.spec.name, emptyMap()))
        if (briefing || "gmail" in ids || "messaging" in ids || "whatsapp" in ids || "notifications" in ids || MAIL.containsMatchIn(request)) {
            add(ToolCall(NotificationsTool.spec.name, mapOf("action" to "read")))
        }
        if (briefing || "device" in ids || "device_info" in ids || "phone_settings" in ids) add(ToolCall(DeviceInfoTool.spec.name, emptyMap()))
        if ("web" in ids || "research" in ids || "web_search" in ids) add(ToolCall(WebSearch.spec.name, mapOf("query" to request)))
    }
}
