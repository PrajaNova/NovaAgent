package com.prajanova.agent.host.phone

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.core.ToolCall
import java.time.LocalDateTime

/** Shows a photo, video, audio file or PDF in shared storage in its viewer. */
object OpenFile : AgentTool {
    override val spec = CoreHolder.spec("open_file")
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
