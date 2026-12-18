package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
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
    override val spec = ToolSpec(
        "create_file",
        "Save content to a new file the user can open or share. Use when asked to make, save, write or export a " +
            "txt, markdown or pdf file (e.g. \"save this as a PDF\", \"make a packing list file\").",
        listOf(
            str("name", "File name, without a folder (e.g. packing list)"),
            enumP("kind", "File type", listOf("txt", "md", "pdf")),
            str("content", "The full text to write into the file"),
        ),
    )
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
