package dev.nova.agent.agent.tools

import dev.nova.agent.agent.ToolCall
import dev.nova.agent.agent.ToolSpec
import dev.nova.agent.agent.exec.PreparedStep
import dev.nova.agent.agent.exec.ToolTexts
import dev.nova.agent.apps.AppEntry
import dev.nova.agent.apps.AppSearch
import java.time.LocalDateTime

/** The installed app [name] means: an exact, prefix or word-prefix match. */
fun findApp(name: String, apps: List<AppEntry>): AppEntry? =
    AppSearch.filter(name, apps).firstOrNull()?.takeIf { it.tier <= AppSearch.WORD_PREFIX }?.app

/** Opens an installed app by name. Top match must be exact, prefix or word-prefix. */
object OpenApp : AgentTool {
    override val spec = ToolSpec("open_app", "Open an installed app by name.", listOf(str("name", "App name")))
    override val triggers = words("open", "launch", "start", "app")
    override val core = true

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val name = call.args.getValue("name")
        val app = findApp(name, env.apps.apps.value) ?: return PreparedStep.Unavailable(ToolTexts.noAppCalled(name))
        return PreparedStep.Ready(ToolTexts.openApp(app.label), needsConfirm = false) {
            env.appActions.launch(app)
            env.screen.appOpened()
            ToolTexts.opening(app.label)
        }
    }
}
