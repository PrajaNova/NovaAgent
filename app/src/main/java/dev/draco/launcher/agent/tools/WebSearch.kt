package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.app.SearchManager
import android.content.Intent

object WebSearch : AgentTool {
    override val spec = ToolSpec(
        "web_search",
        "Search the web in the browser. Only for live or recent information (news, weather, prices, scores) or " +
            "when the user says search or google. Not for facts you know, maths, places or directions.",
        listOf(str("query", "Search query")),
    )
    override val triggers = words("search", "google", "look up", "web", "news", "weather", "price", "latest", "score")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val q = call.args.getValue("query")
        val intent = Intent(Intent.ACTION_WEB_SEARCH).putExtra(SearchManager.QUERY, q)
        return env.intentStep(intent, ToolTexts.searchDesc(q), ToolTexts.searching(q))
    }
}
