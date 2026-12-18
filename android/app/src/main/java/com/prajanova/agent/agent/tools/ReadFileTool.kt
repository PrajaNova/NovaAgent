package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import kotlinx.coroutines.withContext

object ReadFileTool : AgentTool {
    override val spec = CoreHolder.spec("read_file")
    override val triggers = words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val path = call.args.getValue("path")
        return when (val r = withContext(env.io) { env.readFile.read(path) }) {
            is ReadResult.Text -> PreparedStep.Ready(ToolTexts.readDesc(path), needsConfirm = false) {
                if (r.truncated) r.text + ToolTexts.TRUNCATED else r.text
            }
            ReadResult.Blocked -> PreparedStep.Unavailable(ToolTexts.NOT_SHARED)
            ReadResult.NotFound -> PreparedStep.Unavailable(ToolTexts.FILE_NOT_FOUND)
            ReadResult.TooLarge -> PreparedStep.Unavailable(ToolTexts.PDF_TOO_LARGE)
            ReadResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is ReadResult.Unsupported -> PreparedStep.Unavailable(
                if (path.endsWith(".pdf", ignoreCase = true)) ToolTexts.NO_PDF_TEXT else ToolTexts.unsupportedFile(r.reason),
            )
        }
    }
}
