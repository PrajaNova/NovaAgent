package com.prajanova.agent.app.flutter

import android.Manifest
import android.app.AlarmManager
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.host.phone.ScheduleTask
import com.prajanova.agent.platform.schedule.AskMePayload
import com.prajanova.agent.platform.schedule.sendAskMe
import com.prajanova.agent.settings.RuleForm
import com.prajanova.agent.settings.SUGGESTED_RULES
import com.prajanova.agent.settings.hasShowNotificationsPermission
import com.prajanova.agent.settings.historyEntries
import com.prajanova.agent.settings.safeStartActivity
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map

/** `rules.*` over [com.prajanova.agent.platform.schedule.TaskScheduler]; rule checks go through the Rust core. */
internal class RulesBridge(private val env: HostEnv) : HostBridge {
    private val tasks get() = AppGraph.taskScheduler

    override val methods: Map<String, HostMethod> = mapOf(
        "rules.get" to { a -> tasks.get(a.long("id"))?.let(::encode) },
        "rules.check" to { a ->
            when (val c = ScheduleTask.check(formFrom(a).toArgs())) {
                is ScheduleTask.Checked -> mapOf("task" to encode(c.task.copy(name = a.strOrNull("name")?.trim().orEmpty())))
                is ScheduleTask.Ask -> mapOf("ask" to c.question)
            }
        },
        "rules.add" to { a ->
            notificationGate()
            mapOf("id" to tasks.add(HostCodec.taskFrom(a).copy(id = 0L)))
        },
        "rules.update" to { a ->
            notificationGate()
            val task = HostCodec.taskFrom(a)
            // An editor that doesn't send `name` keeps the saved one.
            val name = if (a.containsKey("name")) task.name else tasks.get(task.id)?.name.orEmpty()
            tasks.update(task.copy(name = name))
            null
        },
        "rules.setEnabled" to { a -> tasks.setEnabled(a.long("id"), a.bool("enabled")); null },
        "rules.delete" to { a -> tasks.delete(a.long("id")); null },
        "rules.runNow" to { a -> tasks.runNow(a.long("id")); null },
        "rules.sendWaiting" to { a ->
            val task = tasks.get(a.long("id")) ?: throw HostException("notFound", "That rule is gone")
            val key = task.actionKey ?: throw HostException("refused", "This rule doesn't send anything")
            val result = sendAskMe(
                env.app,
                AskMePayload(task.id, key, task.contact, a.str("text"), noticeId = null, createdMs = a.long("atMs")),
            )
            mapOf("result" to result)
        },
        "rules.suggested" to { _ ->
            SUGGESTED_RULES.map {
                mapOf("title" to it.title, "description" to it.description, "request" to it.request, "time" to it.time, "days" to it.days)
            }
        },
        "rules.exactAlarms" to { _ ->
            val alarms = env.app.getSystemService(AlarmManager::class.java)
            mapOf("allowed" to alarms.canScheduleExactAlarms())
        },
        "rules.openExactAlarms" to { _ ->
            val ctx = env.activity?.activity ?: env.app
            ctx.safeStartActivity(
                Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.fromParts("package", ctx.packageName, null),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            null
        },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        "rules.list" to { _ -> tasks.tasks.map { list -> list.map(::encode) } },
        "rules.runs" to { a ->
            val id = a.long("id")
            combine(tasks.tasks, tasks.runs(id)) { list, runs ->
                val task = list.firstOrNull { it.id == id } ?: return@combine emptyList<HostMap>()
                historyEntries(runs, task, System.currentTimeMillis()).map {
                    mapOf(
                        "atMs" to it.atMs,
                        "status" to it.status.name,
                        "label" to it.label,
                        "text" to it.text,
                        "canSend" to it.canSend,
                    )
                }
            }
        },
    )

    /** A rule shows notifications, so saving one asks for POST_NOTIFICATIONS first (as the Compose screen did). */
    private suspend fun notificationGate() {
        if (hasShowNotificationsPermission(env.app)) return
        val granted = env.activity?.requestPermission(Manifest.permission.POST_NOTIFICATIONS) ?: false
        if (!granted) throw HostException("needsPermission", "Allow notifications so rules can tell you what they did")
    }

    private fun encode(t: ScheduledTask): HostMap {
        val next = if (t.enabled && t.isTimed && t.time.isNotEmpty()) {
            runCatching { t.nextRun(LocalDateTime.now()).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() }.getOrNull()
        } else {
            null
        }
        return HostCodec.task(t, nextRunMs = next)
    }

    private fun formFrom(a: HostArgs): RuleForm {
        val d = RuleForm()
        fun s(k: String, def: String) = a.strOrNull(k) ?: def
        return RuleForm(
            trigger = s("trigger", d.trigger),
            time = s("time", d.time),
            days = s("days", d.days),
            contact = s("contact", d.contact),
            windowFrom = s("windowFrom", d.windowFrom),
            windowTo = s("windowTo", d.windowTo),
            action = s("action", d.action),
            text = s("text", d.text),
            note = s("note", d.note),
            request = s("request", d.request),
            deliver = s("deliver", d.deliver),
            mode = s("mode", d.mode),
        )
    }
}
