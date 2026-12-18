package com.prajanova.agent.agent.tools

import com.prajanova.agent.core.CoreHolder
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import kotlinx.coroutines.withContext

/**
 * Writes the model's content to a new file in Documents/NovaAgent (txt, md or pdf) through MediaStore, so no
 * storage permission is needed and nothing is overwritten. The natural last step of the documents and
 * research skills. Follow it with open_file (returns the saved path).
 */
object CreateFile : AgentTool {
    override val spec = CoreHolder.spec("create_file")
    override val triggers = words("create", "make", "save", "write", "export")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val name = call.args.getValue("name")
        val kind = fileKind(call.args.getValue("kind"))
        val content = call.args.getValue("content")
        if (contentTooLong(content)) return PreparedStep.Unavailable(ToolTexts.FILE_TOO_LONG)
        return PreparedStep.Ready(ToolTexts.createFileDesc(name, kind.ext), needsConfirm = false) {
            when (val r = withContext(env.io) { env.fileCreator.create(name, kind, content) }) {
                is CreateResult.Saved -> ToolTexts.fileSaved(r.displayName, r.location, r.path)
                CreateResult.Failed -> ToolTexts.FILE_FAILED
            }
        }
    }
}
