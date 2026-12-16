package dev.draco.launcher.agent.tools

import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolSpec
import dev.draco.launcher.agent.exec.PreparedStep
import dev.draco.launcher.agent.exec.ToolTexts
import java.time.LocalDateTime
import android.Manifest
import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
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
        "Search the user's files, photos, screenshots and documents, newest first (at most 10). Filters combine: " +
            "words from the name or the app name (screenshot names include the app, e.g. \"sky go\"), the kind, a " +
            "period or exact date, and a limit (1 for \"the latest\"). Each result shows its date and size.",
        listOf(
            str("query", "Words from the file name or app name, e.g. invoice or sky go; leave out if the user gave none", false),
            enumP("folder", "Only this folder; leave out unless the user names it", FindFiles.FOLDERS, false),
            enumP("kind", "Kind of file", FindFiles.KINDS, false),
            enumP("period", "Only files from this period (by modified date)", FindWindow.PERIODS, false),
            str("date", "Only files from this exact day, as yyyy-MM-dd; use instead of period for a named date", false),
            ParamSpec("limit", ParamType.INT, "How many files at most (1 to 10); 1 for \"the latest\"", false),
        ),
    )
    override val triggers = words("file", "pdf", "doc", "photo", "picture", "image", "download", "read", "csv", "txt", "screenshot")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val query = call.args["query"].orEmpty().trim()
        val window = FindWindow.resolve(call.args["period"], call.args["date"], now, ZoneId.systemDefault())
            ?: return PreparedStep.Unavailable(ToolTexts.BAD_FIND_DATE)
        val limit = call.args["limit"]?.toIntOrNull()
        val label = listOfNotNull(query.ifEmpty { null }, call.args["date"] ?: call.args["period"]?.replace('_', ' ')).joinToString(" ")
        return when (val r = withContext(env.io) {
            env.findFiles.find(
                query, call.args["folder"], call.args["kind"], window.sinceMs, window.untilMs, limit ?: FindFiles.MAX_RESULTS,
            )
        }) {
            FindResult.NeedsPermission ->
                PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is FindResult.Found -> PreparedStep.Ready(ToolTexts.findDesc(label), needsConfirm = false) {
                describeFound(label, r.files)
            }
        }
    }
}
