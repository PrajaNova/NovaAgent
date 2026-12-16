package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import kotlinx.coroutines.withContext

object FindFilesTool : AgentTool {
    override val spec = ToolSpec(
        "find_files", "List the user's files, photos, screenshots and documents, newest first (top 10).",
        listOf(
            str("query", "Words from the file name, only if the user gave one (e.g. invoice); leave out otherwise", false),
            enumP("folder", "Only this folder; leave out unless the user names it", FindFiles.FOLDERS, false),
            enumP("kind", "Kind of file", FindFiles.KINDS, false),
        ),
    )
    override val triggers = words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val query = call.args["query"].orEmpty().trim()
        return when (val r = withContext(env.io) { env.findFiles.find(query, call.args["folder"], call.args["kind"]) }) {
            FindResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is FindResult.Found -> PreparedStep.Ready(ToolTexts.findDesc(query), needsConfirm = false) {
                describeFound(query, r.files)
            }
        }
    }
}
