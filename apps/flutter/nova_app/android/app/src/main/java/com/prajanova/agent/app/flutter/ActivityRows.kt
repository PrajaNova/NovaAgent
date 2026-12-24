package com.prajanova.agent.app.flutter

import com.prajanova.agent.core.ChatEntity
import uniffi.nova_ffi.RunRecord
import uniffi.nova_ffi.TurnSummary

/**
 * `activity.list` rows (apps/flutter/SPEC.md "As built on Android"), from recorded turns and rule runs. Pure, so the
 * shapes are unit-tested on the JVM.
 *
 * - A turn row: `{atMs, kind:"turn", source:"chat"|"bubble", title, result, steps, chatId?}`. A turn's chat isn't
 *   recorded, so `chatId` is a match: the newest turn that started in the 10 minutes before a chat was last saved.
 * - A rule run: `{atMs, kind:"rule", source:"rule", title, result, text, ruleId, steps}`; its steps come from the rule
 *   turn ("task" source) that started in the 10 minutes before the run was recorded.
 */
internal object ActivityRows {
    const val MAX_TURNS = 200
    private const val MATCH_WINDOW_MS = 10 * 60 * 1000L

    data class Rule(val id: Long, val title: String, val runs: List<RunRecord>)

    fun source(turnSource: String): String = when (turnSource) {
        "bubble" -> "bubble"
        "task" -> "rule"
        else -> "chat"
    }

    fun result(status: String): String = when (status) {
        "ok" -> "Done"
        "cancelled" -> "Stopped"
        else -> "Failed"
    }

    fun build(turns: List<TurnSummary>, chats: List<ChatEntity>, rules: List<Rule>, limit: Int, before: Long?): List<HostMap> {
        val chatOf = HashMap<Pair<Long, Long>, String>()
        for (c in chats) {
            turns.filter { it.source != "task" && it.startedAtMs <= c.updatedAt && it.startedAtMs > c.updatedAt - MATCH_WINDOW_MS }
                .maxByOrNull { it.startedAtMs }
                ?.let { chatOf.putIfAbsent(it.turnId to it.startedAtMs, c.id) }
        }
        val rows = ArrayList<HostMap>()
        for (t in turns) {
            if (t.source == "task") continue
            rows += buildMap {
                put("atMs", t.startedAtMs)
                put("kind", "turn")
                put("source", source(t.source))
                put("title", t.input)
                put("result", result(t.status))
                put("steps", t.steps)
                chatOf[t.turnId to t.startedAtMs]?.let { put("chatId", it) }
            }
        }
        val ruleTurns = turns.filter { it.source == "task" }
        for (rule in rules) {
            for (r in rule.runs) {
                val turn = ruleTurns.filter { it.startedAtMs <= r.atMs && it.startedAtMs > r.atMs - MATCH_WINDOW_MS }.maxByOrNull { it.startedAtMs }
                rows += mapOf(
                    "atMs" to r.atMs,
                    "kind" to "rule",
                    "source" to "rule",
                    "title" to rule.title,
                    "result" to r.result,
                    "text" to r.text,
                    "ruleId" to rule.id,
                    "steps" to (turn?.steps ?: listOfNotNull(r.text.takeIf { it.isNotBlank() })),
                )
            }
        }
        return rows
            .filter { before == null || (it["atMs"] as Long) < before }
            .sortedByDescending { it["atMs"] as Long }
            .take(limit.coerceIn(1, 500))
    }
}
