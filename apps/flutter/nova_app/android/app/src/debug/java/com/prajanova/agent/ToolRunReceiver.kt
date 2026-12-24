package com.prajanova.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.host.phone.StepExecutor
import java.time.LocalDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val TOOL_RUN_REFUSED = "NovaTool refused: asks first"

internal fun parseToolArgs(raw: String?): Map<String, String> {
    if (raw.isNullOrBlank()) return emptyMap()
    val obj = JSONObject(raw)
    val out = LinkedHashMap<String, String>()
    for (key in obj.keys()) {
        val value = obj.opt(key)
        if (value != null && value != JSONObject.NULL) {
            out[key] = value.toString()
        }
    }
    return out
}

internal suspend fun runToolIfAllowed(
    call: ToolCall,
    executor: StepExecutor,
    now: LocalDateTime = LocalDateTime.now(),
    requiresConfirm: (String) -> Boolean = { CoreHolder.requiresConfirm(it) },
): String {
    val key = CoreHolder.policyKey(call.tool, call.args["action"])
    if (requiresConfirm(key)) return TOOL_RUN_REFUSED
    return when (val step = executor.prepare(listOf(call), now).single()) {
        is PreparedStep.Ready -> executor.runAll(listOf(step)).single()
        is PreparedStep.Unavailable -> step.message
        is PreparedStep.ChooseContact -> "choose contact: ${step.options.joinToString()}"
    }
}

/**
 * Debug only: runs a tool that `nova-policy` allows without asking, logging the result under `NovaTool`.
 * `adb shell am broadcast -n com.prajanova.agent/.ToolRunReceiver --es tool whatsapp --es args '{"action":"read","contact":"Test Friend"}'`.
 * Only adb holds the DUMP permission it asks for. Any tool that asks first (or is refused) logs `NovaTool refused: asks first`.
 */
class ToolRunReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val tool = intent.getStringExtra("tool")?.trim().orEmpty()
        if (tool.isEmpty()) return
        val rawArgs = intent.getStringExtra("args")
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            try {
                val call = ToolCall(tool, parseToolArgs(rawArgs))
                val result = runToolIfAllowed(call, AppGraph.toolExecutor)
                Log.i("NovaTool", result)
            } catch (e: Throwable) {
                Log.e("NovaTool", "failed: ${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
