package com.prajanova.agent.agent.tools

import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import kotlinx.coroutines.withContext

/** A time window on a file's modified time, in epoch ms: [sinceMs] inclusive, [untilMs] exclusive, null = open. */
data class FindWindow(val sinceMs: Long?, val untilMs: Long?) {
    companion object {
        val PERIODS = listOf("today", "yesterday", "last_7_days", "last_30_days")

        /** The window for [period] or an exact [date] (yyyy-MM-dd, wins), or null when either is unreadable. */
        fun resolve(period: String?, date: String?, now: LocalDateTime, zone: ZoneId): FindWindow? {
            fun ms(t: LocalDateTime) = t.atZone(zone).toInstant().toEpochMilli()
            if (date != null) {
                val day = try { LocalDate.parse(date.trim()) } catch (_: DateTimeParseException) { return null }
                return FindWindow(ms(day.atStartOfDay()), ms(day.plusDays(1).atStartOfDay()))
            }
            val today = now.toLocalDate()
            return when (period?.trim()?.lowercase()) {
                null -> FindWindow(null, null)
                "today" -> FindWindow(ms(today.atStartOfDay()), ms(today.plusDays(1).atStartOfDay()))
                "yesterday" -> FindWindow(ms(today.minusDays(1).atStartOfDay()), ms(today.atStartOfDay()))
                "last_7_days" -> FindWindow(ms(now.minusDays(7)), null)
                "last_30_days" -> FindWindow(ms(now.minusDays(30)), null)
                else -> null
            }
        }
    }
}

object FindFilesTool : AgentTool {
    override val spec = ToolSpec(
        "find_files",
        "Search the user's files, photos, screenshots and documents, newest first (max 10). Filters combine; " +
            "each result shows its date and size.",
        listOf(
            str("query", "Words from the name or app name, e.g. invoice or sky go", false),
            enumP("folder", "Only this folder; leave out unless the user names it", FindFiles.FOLDERS, false),
            enumP("kind", "Kind of file", FindFiles.KINDS, false),
            enumP("period", "Modified period", FindWindow.PERIODS, false),
            str("date", "Exact day, yyyy-MM-dd", false),
            ParamSpec("limit", ParamType.INT, "Max files (1-10); 1 for the latest", false),
            str("showing", "What a picture shows, e.g. a TV guide; looks inside the newest pictures (slow)", false),
        ),
        directReply = true,
    )
    override val triggers = words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val query = call.args["query"].orEmpty().trim()
        val window = FindWindow.resolve(call.args["period"], call.args["date"], now, ZoneId.systemDefault())
            ?: return PreparedStep.Unavailable(ToolTexts.BAD_FIND_DATE)
        val showing = call.args["showing"]?.trim()?.ifEmpty { null }
        // Only pictures can be looked at, so a "showing" search without a kind searches images.
        val kind = call.args["kind"] ?: if (showing != null) "image" else null
        // Looking inside pictures costs seconds each, so only the newest few are checked.
        val limit = if (showing != null) VISION_CANDIDATES else call.args["limit"]?.toIntOrNull()
        val label = listOfNotNull(query.ifEmpty { null }, call.args["date"] ?: call.args["period"]?.replace('_', ' ')).joinToString(" ")
        return when (val r = withContext(env.io) {
            env.findFiles.find(
                query, call.args["folder"], kind, window.sinceMs, window.untilMs, limit ?: FindFiles.MAX_RESULTS,
            )
        }) {
            FindResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is FindResult.Found -> PreparedStep.Ready(ToolTexts.findDesc(label), needsConfirm = false) {
                if (showing == null) describeFound(label, r.files) else checkPictures(r.files, showing, label, env)
            }
        }
    }

    private const val VISION_CANDIDATES = 6

    /** Keeps the pictures the vision model says show [showing]; non-pictures are dropped. Says so if it can't look. */
    private suspend fun checkPictures(files: List<FoundFile>, showing: String, label: String, env: ToolEnv): String {
        val pictures = files.filter { it.mime.startsWith("image/") }
        val kept = ArrayList<FoundFile>()
        for (f in pictures) {
            val answer = env.lookAtImage(f.path, "Does this image show $showing? Answer only yes or no.")
                ?: return ToolTexts.NO_VISION
            if (answer.trim().startsWith("yes", ignoreCase = true)) kept += f
        }
        val what = listOf(label, "showing $showing").filter { it.isNotBlank() }.joinToString(" ")
        return if (kept.isEmpty()) {
            "No files matching $what (checked the ${pictures.size} newest). Tell the user none matched."
        } else {
            describeFound(what, kept)
        }
    }
}
