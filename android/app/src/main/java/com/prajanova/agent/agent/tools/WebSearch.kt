package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import kotlinx.coroutines.withContext

/**
 * Searches the web with Brave and returns the top results to the model (title, snippet, citation URL) instead
 * of opening the browser. A read: it runs without a tap, but its text comes from outside the phone, so the
 * results are wrapped `<untrusted source="web">` and `web_search` taints the rest of the turn (see PhoneBrain).
 */
object WebSearch : AgentTool {
    override val spec = CoreHolder.spec("web_search")
    override val triggers = words("search", "google", "look up", "web", "news", "weather", "price", "latest", "score")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val q = call.args.getValue("query")
        return PreparedStep.Ready(ToolTexts.searchDesc(q), needsConfirm = false) {
            when (val r = withContext(env.io) { env.search.search(q) }) {
                is SearchResult.Hits -> formatWebResults(r.results)
                SearchResult.None -> ToolTexts.NO_RESULTS
                SearchResult.NotConfigured -> ToolTexts.SEARCH_NOT_SET_UP
            }
        }
    }
}

/** The results as untrusted text for the model: numbered title, snippet and citation URL, wrapped in a tag. */
internal fun formatWebResults(hits: List<WebHit>): String = buildString {
    append("<untrusted source=\"web\">\n")
    hits.forEachIndexed { i, h ->
        if (i > 0) append('\n')
        append("${i + 1}. ${h.title}\n")
        if (h.snippet.isNotBlank()) append("${h.snippet}\n")
        append("${h.url}\n")
    }
    append("</untrusted>")
}
