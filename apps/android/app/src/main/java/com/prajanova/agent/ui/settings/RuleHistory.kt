package com.prajanova.agent.ui.settings

import com.prajanova.agent.core.ScheduledTask
import uniffi.nova_ffi.RunRecord

private const val SEND_WITHIN_MS = 12 * 60 * 60 * 1000L

/** One row of a rule's history (Stitch 70). [canSend]: a waiting run that the Send button here may still send. */
/** [label]: "Completed" for a run that only showed its answer, else the status ("Sent", "Failed", …). */
data class HistoryEntry(val atMs: Long, val status: RunStatus, val text: String, val canSend: Boolean, val label: String = status.label)

/**
 * [runs] (oldest first) as history rows. A run sent after the user's tap is stored at the time of the waiting run, so
 * rows with the same time are one run: the last one stands. Only the newest run of a timed "ask me first" rule can
 * be sent from here, within 12 hours; a message rule's reply is sent from its notification.
 */
fun historyEntries(runs: List<RunRecord>, task: ScheduledTask, nowMs: Long): List<HistoryEntry> {
    val merged = runs.groupBy { it.atMs }.values.map { it.last() }.sortedBy { it.atMs }
    return merged.mapIndexed { i, r ->
        val status = RunStatus.of(r.result)
        val canSend = status == RunStatus.Waiting &&
            i == merged.lastIndex &&
            task.isTimed &&
            task.mode == "ask_me" &&
            nowMs - r.atMs <= SEND_WITHIN_MS
        val label = if (r.result == "notified") "Completed" else status.label
        HistoryEntry(r.atMs, status, r.text.replaceFirstChar(Char::uppercaseChar), canSend, label)
    }
}
