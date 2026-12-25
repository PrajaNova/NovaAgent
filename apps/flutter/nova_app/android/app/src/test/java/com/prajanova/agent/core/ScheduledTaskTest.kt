package com.prajanova.agent.core

import com.prajanova.agent.platform.schedule.runTask

import android.app.AlarmManager
import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import com.prajanova.agent.host.phone.ScheduleTask
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import uniffi.nova_ffi.TasksStore
import com.prajanova.agent.platform.schedule.TaskAlarmReceiver
import com.prajanova.agent.platform.schedule.TaskScheduler
import com.prajanova.agent.platform.schedule.TaskWorker

@RunWith(RobolectricTestRunner::class)
class ScheduledTaskTest {
    private val wed = LocalDateTime.parse("2026-12-16T07:00") // a Wednesday

    private fun next(days: String, now: LocalDateTime, time: String = "07:00") = ScheduledTask(1, "x", time, days).nextRun(now).toString()

    @Test fun nextRunSkipsToTheRightDay() {
        assertEquals("2026-12-16T07:00", next("daily", wed.minusMinutes(1)))
        assertEquals("2026-12-17T07:00", next("daily", wed)) // just fired: tomorrow, not now again
        assertEquals("2026-12-21T07:00", next("weekdays", wed.plusDays(2)))
        assertEquals("2026-12-19T07:00", next("weekends", wed))
        assertEquals("2026-12-23T07:00", next("wednesday", wed))
        assertEquals("2026-12-20T07:00", next("sunday", wed))
    }

    @Test fun alarmsFollowTheTasks() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = TasksStore.openInMemory()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        val s = TaskScheduler(app, store) { wed }
        s.add(ScheduledTask(request = "briefing", time = "07:00", days = "daily"))
        s.add(ScheduledTask(request = "news", time = "20:00", days = "daily"))
        s.armAll() // again: replaces, doesn't add
        assertEquals(2, alarms.scheduledAlarms.size)
        assertEquals(
            listOf("2026-12-16T20:00", "2026-12-17T07:00").map { LocalDateTime.parse(it).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() },
            alarms.scheduledAlarms.map { it.triggerAtMs }.sorted(),
        )
        s.delete(s.tasks.first().first { it.request == "news" }.id)
        assertEquals(1, alarms.scheduledAlarms.size)
        store.close()
    }

    @Test fun receiverReArmsAlarmsOnBootAndRun() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().build())
        val id = AppGraph.taskScheduler.add(ScheduledTask(request = "briefing", time = "07:00", days = "daily"))
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        alarms.scheduledAlarms.clear()

        TaskAlarmReceiver().onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val deadline = System.currentTimeMillis() + 3_000L
        while (alarms.scheduledAlarms.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, alarms.scheduledAlarms.size)

        alarms.scheduledAlarms.clear()
        TaskAlarmReceiver().onReceive(app, Intent(TaskScheduler.ACTION_RUN).setData(Uri.parse("nova-task:$id")))
        val wm = WorkManager.getInstance(app)
        val deadline2 = System.currentTimeMillis() + 3_000L
        while ((alarms.scheduledAlarms.isEmpty() || wm.getWorkInfosForUniqueWork("task_$id").get().isEmpty()) &&
            System.currentTimeMillis() < deadline2
        ) {
            Thread.sleep(20)
        }
        assertEquals(1, alarms.scheduledAlarms.size)
        assertTrue(wm.getWorkInfosForUniqueWork("task_$id").get().isNotEmpty())
        AppGraph.taskScheduler.delete(id)
    }

    private class FakeTools : StepExecutor {
        val prepared = mutableListOf<ToolCall>()
        val ran = mutableListOf<ToolCall>()
        override suspend fun prepare(calls: List<ToolCall>, now: LocalDateTime): List<PreparedStep> {
            prepared += calls
            return calls.map { PreparedStep.Ready("d") { ran += it; "result of ${it.tool} q=${it.args["query"]}" } }
        }
        override fun prepareChosen(call: ToolCall, option: ContactOption) = error("unused")
        override suspend fun runAll(steps: List<PreparedStep.Ready>) = steps.map { it.run() }
    }

    @Test fun readToolRunsAndReturnsResultToModel() = runBlocking {
        val tools = FakeTools()
        var seen: ToolResult? = null
        val answer = runTask(
            brain = PhoneTurns { _, _, _ ->
                flow {
                    val reply = CompletableDeferred<ToolResult>()
                    emit(TurnEvent.ToolRequest(0, ToolCall("device_info", emptyMap()), reply))
                    seen = reply.await()
                    emit(TurnEvent.TextDelta("Battery is 80%"))
                    emit(TurnEvent.Done)
                }
            },
            tools = tools,
            request = "what is my battery level",
            now = wed,
        )
        assertEquals("Battery is 80%", answer)
        assertEquals(listOf(ToolCall("device_info", emptyMap())), tools.ran)
        assertEquals(ToolResult("result of device_info q=null", isError = false), seen)
    }

    /** Owner decision 2026-12-24: rule runs skip nova-policy for now, so an action the model calls runs too. */
    @Test fun actionToolRunsWithoutPolicyCheck() = runBlocking {
        val call = ToolCall("set_alarm", mapOf("time" to "07:00"))
        val tools = FakeTools()
        var seen: ToolResult? = null
        runTask(
            brain = PhoneTurns { _, _, _ ->
                flow {
                    val reply = CompletableDeferred<ToolResult>()
                    emit(TurnEvent.ToolRequest(0, call, reply, requireConfirm = true))
                    seen = reply.await()
                    emit(TurnEvent.Done)
                }
            },
            tools = tools,
            request = "wake me at seven",
            now = wed,
        )
        assertEquals(listOf(call), tools.ran)
        assertEquals(false, seen?.isError)
    }

    @Test fun ruleMakingToolsAreRefusedInsideTaskRule() = runBlocking {
        for (tool in listOf("schedule_task", "change_rule", "delete_rule")) {
            val tools = FakeTools()
            var seen: ToolResult? = null
            runTask(
                brain = PhoneTurns { _, _, _ ->
                    flow {
                        val reply = CompletableDeferred<ToolResult>()
                        emit(TurnEvent.ToolRequest(0, ToolCall(tool, emptyMap()), reply))
                        seen = reply.await()
                        emit(TurnEvent.Done)
                    }
                },
                tools = tools,
                request = "make a rule",
                now = wed,
            )
            assertTrue("$tool must not run", tools.ran.isEmpty())
            assertEquals(tool, ToolResult(TaskWorker.RULE_NOT_ALLOWED, isError = true), seen)
        }
    }

    @Test fun webSearchQueryIsReplacedWithRuleRequest() = runBlocking {
        val tools = FakeTools()
        var seen: ToolResult? = null
        runTask(
            brain = PhoneTurns { _, _, _ ->
                flow {
                    val reply = CompletableDeferred<ToolResult>()
                    emit(TurnEvent.ToolRequest(0, ToolCall("web_search", mapOf("query" to "leaked phone note")), reply))
                    seen = reply.await()
                    emit(TurnEvent.Done)
                }
            },
            tools = tools,
            request = "latest tech news",
            now = wed,
        )
        assertEquals(listOf(ToolCall("web_search", mapOf("query" to "latest tech news"))), tools.ran)
        assertEquals(ToolResult("result of web_search q=latest tech news", isError = false), seen)
    }

    @Test fun aReminderIsShownWithoutTheModel() = runBlocking {
        assertEquals("Take my pills", runTask({ _, _, _ -> error("no model") }, FakeTools(), "remind me to take my pills", wed))
    }

    private fun answer(vararg events: TurnEvent) = runBlocking {
        runTask(PhoneTurns { _, _, _ -> flow { events.forEach { emit(it) } } }, FakeTools(), "x", wed)
    }

    @Test fun thereIsAlwaysSomethingToShow() {
        assertEquals("Good morning", answer(TurnEvent.TextDelta("Good "), TurnEvent.TextDelta("morning"), TurnEvent.Done))
        assertEquals("No memory", answer(TurnEvent.Failed("No memory", true)))
        assertEquals(TaskWorker.FAILED, answer(TurnEvent.Done))
    }

    @Test fun theScheduleIsTakenOutOfTheUsersWords() {
        val w = ScheduleTask::withoutWhen
        assertEquals("give me my briefing", w("every morning at 7 give me my briefing"))
        assertEquals("tell me my meetings", w("On weekdays at 8:30 am, tell me my meetings"))
        assertEquals("remind me about the meeting at 9", w("every day at 8 remind me about the meeting at 9"))
        assertEquals("summarise my notes", w("summarise my notes every Monday at 9 in the morning"))
        assertEquals(null, w("make it 8 instead"))
        assertEquals(null, w("every day at 7"))
    }
    @Test fun messageRuleIsNotArmed() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val store = TasksStore.openInMemory()
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        alarms.scheduledAlarms.clear()
        val s = TaskScheduler(app, store) { wed }
        s.add(ScheduledTask(request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp", action = "send_text", text = "hi"))
        assertEquals(0, alarms.scheduledAlarms.size)
        assertEquals(listOf("Mom"), s.messageRules.map { it.contact })
        s.add(ScheduledTask(request = "briefing", time = "07:00", days = "daily"))
        assertEquals(1, alarms.scheduledAlarms.size)
        assertEquals(1, s.messageRules.size)
        val id = s.tasks.first().first { it.trigger == "time" }.id
        s.recordRun(id, "sent", "Sent to Mom")
        assertEquals(listOf("Sent to Mom"), s.runs(id).first().map { it.text })
        assertEquals("sent", s.get(id)!!.lastResult)
        store.close()
    }

    @Test fun scheduleToolMissingTextAsksWhatToSend() {
        val step = ScheduleTask.check(mapOf("time" to "22:00", "contact" to "Mom"))
        assertEquals(ScheduleTask.Ask("What should I send?"), step)
        val ok = ScheduleTask.check(mapOf("time" to "22:00", "contact" to "Mom", "text" to "Goodnight"))
        assertEquals("send_text", (ok as ScheduleTask.Checked).task.action)
    }

    @Test fun scheduleToolMessageNeedsNotificationAccess() {
        val rule = ScheduledTask(request = "", time = "", days = "", trigger = "message", contact = "Mom", app = "whatsapp", action = "write_reply", note = "x")
        assertEquals(com.prajanova.agent.host.phone.ToolTexts.NEED_NOTIFICATION_ACCESS, ScheduleTask.missingAccess(rule, notices = false, screen = true)?.message)
        assertEquals(null, ScheduleTask.missingAccess(rule, notices = true, screen = false))
        val send = ScheduledTask(request = "", time = "22:00", days = "daily", contact = "Mom", app = "whatsapp", action = "send_text", text = "hi")
        assertTrue(ScheduleTask.missingAccess(send, notices = true, screen = false) != null)
    }

    @Test fun oldTaskStillDescribedAsBefore() {
        val t = ScheduledTask(request = "briefing", time = "07:00", days = "daily")
        assertEquals("Every day at 07:00 · Agent: briefing → notification", t.describe)
        assertEquals("Every day at 07:00", t.whenText)
    }

}
