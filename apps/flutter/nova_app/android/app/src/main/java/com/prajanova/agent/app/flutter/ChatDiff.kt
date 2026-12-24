package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.HomeUiState

/**
 * Turns successive chat states into `chat.state` events: the first is the full state with `items`; after that each
 * event carries `order` (every item key, in order) and `upserts` (only the items whose encoding changed). One per
 * watch, so a late subscriber starts with a full state.
 */
internal class ChatDiff(private val steps: (Long) -> List<StepUi>) {
    private var last: Map<String, HostMap>? = null

    /** [showStats]: Settings "reply stats"; turning it over re-sends every item whose card changes. */
    fun next(s: HomeUiState, showStats: Boolean = true): HostMap {
        val encoded = LinkedHashMap<String, HostMap>()
        for (item in s.thread) encoded[HostCodec.itemKey(item)] = HostCodec.item(item, steps, showStats)
        val prev = last
        last = encoded
        val out = HostCodec.chatHeader(s)
        if (prev == null) {
            out["items"] = encoded.values.toList()
        } else {
            out["order"] = encoded.keys.toList()
            out["upserts"] = encoded.filter { (k, v) -> prev[k] != v }.values.toList()
        }
        return out
    }
}

/**
 * Remembers the status lines a running streamed turn has shown, as its steps: earlier ones done, the latest one
 * running, and tools queued behind the current card as one to-do step. All steps are done once the turn ends.
 */
internal class StepTracker {
    private val seen = HashMap<Long, MutableList<String>>()
    private var last: HomeUiState = HomeUiState()

    fun observe(s: HomeUiState) {
        last = s
        val live = HashSet<Long>()
        for (item in s.thread) {
            val stream = (item as? com.prajanova.agent.chat.ThreadItem.AgentItem)?.card as? com.prajanova.agent.chat.AgentCard.Stream
                ?: continue
            live += item.turnId
            val list = seen.getOrPut(item.turnId) { mutableListOf() }
            val label = stream.status?.takeIf { it.isNotBlank() }
            if (stream.running && label != null && list.lastOrNull() != label) list += label
        }
        seen.keys.retainAll(live)
    }

    /** Steps of [turnId] in the state last given to [observe]. */
    fun steps(turnId: Long): List<StepUi> {
        val stream = (last.thread.lastOrNull { it.turnId == turnId && it is com.prajanova.agent.chat.ThreadItem.AgentItem }
            as? com.prajanova.agent.chat.ThreadItem.AgentItem)?.card as? com.prajanova.agent.chat.AgentCard.Stream
            ?: return emptyList()
        return stepsFor(seen[turnId].orEmpty(), stream)
    }

    companion object {
        fun stepsFor(labels: List<String>, stream: com.prajanova.agent.chat.AgentCard.Stream): List<StepUi> = buildList {
            labels.forEachIndexed { i, l ->
                val running = stream.running && stream.toolCard == null && i == labels.lastIndex
                add(StepUi(l, if (running) "running" else "done"))
            }
            val tool = stream.toolCard as? com.prajanova.agent.chat.AgentCard.Confirm
            if (stream.running && tool != null) add(StepUi(tool.lines.joinToString(", "), "running"))
            if (stream.running && stream.queuedTools > 0) {
                add(StepUi(if (stream.queuedTools == 1) "1 more action" else "${stream.queuedTools} more actions", "todo"))
            }
        }
    }
}
