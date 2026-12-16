package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import dev.draco.launcher.apps.AppEntry
import dev.draco.launcher.apps.AppSearch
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
            ToolTexts.opening(app.label)
        }
    }
}
