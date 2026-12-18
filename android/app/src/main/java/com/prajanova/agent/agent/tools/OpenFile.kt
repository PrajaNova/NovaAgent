package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import com.prajanova.agent.agent.exec.viewableMime

/** Shows a photo, video, audio file or PDF in shared storage in its viewer. */
object OpenFile : AgentTool {
    override val spec = ToolSpec(
        "open_file", "Open a photo, screenshot, video, audio file or PDF on screen. Use a path from find_files.",
        listOf(str("path", "Full path from find_files")),
    )
    override val triggers = words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val file = gateSharedFile(call.args.getValue("path"), env.sharedRoot()) ?: return PreparedStep.Unavailable(ToolTexts.NOT_SHARED)
        if (!file.isFile) return PreparedStep.Unavailable(ToolTexts.FILE_NOT_FOUND)
        val mime = viewableMime(file.name) ?: return PreparedStep.Unavailable(ToolTexts.CANT_OPEN_KIND)
        return PreparedStep.Ready(ToolTexts.openDesc(file.path), needsConfirm = false) {
            if (env.openFile(file, mime)) ToolTexts.opened(file.path) else ToolTexts.NO_APP_FOR_INTENT
        }
    }
}
