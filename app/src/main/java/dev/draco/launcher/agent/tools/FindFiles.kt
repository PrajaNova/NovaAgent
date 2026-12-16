package dev.draco.launcher.agent.tools

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import dev.draco.launcher.ui.chat.formatFileSize
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class FoundFile(val name: String, val path: String, val size: Long, val modifiedMs: Long, val mime: String)

sealed interface FindResult {
    data object NeedsPermission : FindResult
    data class Found(val files: List<FoundFile>) : FindResult
}

/**
 * find_files: MediaStore Files rows whose name contains the query, in the shared folders only, newest first,
 * top [MAX_RESULTS]. Every path passes [gateSharedFile]. [query] runs a selection with its bound args and
 * returns rows in [PROJECTION] order, newest first.
 */
class FindFiles(
    private val root: () -> File?,
    private val hasAccess: () -> Boolean,
    private val query: (selection: String, args: Array<String>) -> Cursor?,
) {
    /**
     * [name]: every word must appear in the file name (case-insensitive; `_`, `-` and `.` count as spaces, so
     * "sky go" finds `Screenshot_…_Sky Go.jpg`). [sinceMs]/[untilMs]: modified in that window (epoch ms,
     * since inclusive, until exclusive). [limit]: at most this many files, 1..[MAX_RESULTS].
     */
    fun find(
        name: String,
        folder: String?,
        kind: String?,
        sinceMs: Long? = null,
        untilMs: Long? = null,
        limit: Int = MAX_RESULTS,
    ): FindResult {
        if (!hasAccess()) return FindResult.NeedsPermission
        val base = root() ?: return FindResult.Found(emptyList())
        val folders = if (folder == null) FOLDERS else FOLDERS.filter { it.equals(folder, ignoreCase = true) }
        if (folders.isEmpty()) return FindResult.Found(emptyList())
        // The kind's MIME filter runs in the query too, so an older match isn't cut off by [MAX_SCANNED].
        val mime = kind?.let { mimeFilter(it) }
        val words = name.split(' ', '\t').filter { it.isNotBlank() }
        val likes = if (words.isEmpty()) listOf("") else words
        val selection = likes.joinToString(" AND ") { "${MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'" } +
            " AND ${MediaColumns.MIME_TYPE} IS NOT NULL AND (" +
            folders.joinToString(" OR ") { "${MediaColumns.RELATIVE_PATH} LIKE ? ESCAPE '\\'" } + ")" +
            (mime?.let { " AND ${it.first}" } ?: "") +
            (sinceMs?.let { " AND ${MediaColumns.DATE_MODIFIED} >= ?" } ?: "") +
            (untilMs?.let { " AND ${MediaColumns.DATE_MODIFIED} < ?" } ?: "")
        val args = (likes.map { "%${escapeLike(it)}%" } + folders.map { "${escapeLike(it)}/%" } + (mime?.second ?: emptyList()) +
            listOfNotNull(sinceMs?.let { (it / 1000).toString() }, untilMs?.let { (it / 1000).toString() })).toTypedArray()
        val cap = limit.coerceIn(1, MAX_RESULTS)
        val out = ArrayList<FoundFile>()
        // The gate checks below still run: the query narrows rows, it doesn't vouch for them.
        query(selection, args)?.use { c ->
            var scanned = 0
            while (out.size < cap && scanned++ < MAX_SCANNED && c.moveToNext()) {
                val display = c.getString(0) ?: continue
                val rel = c.getString(1)?.trimEnd('/') ?: continue
                val mimeType = c.getString(4).orEmpty()
                val plain = display.replace('_', ' ').replace('-', ' ').replace('.', ' ')
                if (words.any { !plain.contains(it.replace('_', ' ').replace('-', ' ').replace('.', ' '), ignoreCase = true) }) continue
                val modifiedMs = c.getLong(3) * 1000
                if (sinceMs != null && modifiedMs < sinceMs) continue
                if (untilMs != null && modifiedMs >= untilMs) continue
                if (folders.none { rel.substringBefore('/').equals(it, ignoreCase = true) }) continue
                if (kind != null && !kindMatches(kind, mimeType, rel, display)) continue
                val file = gateSharedFile("${base.path}/$rel/$display", base) ?: continue
                out += FoundFile(display, file.path, c.getLong(2), modifiedMs, mimeType)
            }
        }
        return FindResult.Found(out)
    }

    companion object {
        val FOLDERS = listOf("Download", "Documents", "Pictures", "DCIM", "Music", "Movies")
        val KINDS = listOf("pdf", "image", "screenshot", "video", "audio", "doc")
        val PROJECTION = arrayOf(
            MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.SIZE,
            MediaColumns.DATE_MODIFIED, MediaColumns.MIME_TYPE,
        )
        const val MAX_RESULTS = 10
        /** Rows the query returns at most (and so rows scanned). */
        private const val MAX_SCANNED = 200

        private fun escapeLike(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

        fun create(context: Context): FindFiles {
            val resolver = context.applicationContext.contentResolver
            return FindFiles(
                root = { sharedRoot() },
                hasAccess = Environment::isExternalStorageManager,
                query = { selection, args ->
                    val queryArgs = Bundle().apply {
                        putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                        putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
                        putString(ContentResolver.QUERY_ARG_SQL_SORT_ORDER, "${MediaColumns.DATE_MODIFIED} DESC")
                        putInt(ContentResolver.QUERY_ARG_LIMIT, MAX_SCANNED)
                    }
                    resolver.query(
                        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), PROJECTION, queryArgs, null,
                    )
                },
            )
        }

        /** SQL clause and args narrowing rows to [kind]; null for kinds checked only in [kindMatches]. */
        private fun mimeFilter(kind: String): Pair<String, List<String>>? = when (kind.lowercase(Locale.US)) {
            "pdf" -> "${MediaColumns.MIME_TYPE} = ?" to listOf("application/pdf")
            "image", "screenshot" -> "${MediaColumns.MIME_TYPE} LIKE ?" to listOf("image/%")
            "video" -> "${MediaColumns.MIME_TYPE} LIKE ?" to listOf("video/%")
            "audio" -> "${MediaColumns.MIME_TYPE} LIKE ?" to listOf("audio/%")
            else -> null
        }

        private fun kindMatches(kind: String, mime: String, rel: String, name: String): Boolean {
            val m = mime.lowercase(Locale.US)
            return when (kind.lowercase(Locale.US)) {
                "pdf" -> m == "application/pdf"
                "image" -> m.startsWith("image/")
                "screenshot" -> m.startsWith("image/") &&
                    (rel.split('/').any { it.equals("Screenshots", ignoreCase = true) } || name.startsWith("Screenshot", ignoreCase = true))
                "video" -> m.startsWith("video/")
                "audio" -> m.startsWith("audio/")
                "doc" -> m == "application/pdf" || m.startsWith("text/") || m == "application/msword" ||
                    m == "application/rtf" || m.startsWith("application/vnd.openxmlformats-officedocument") ||
                    m.startsWith("application/vnd.oasis.opendocument") || m.startsWith("application/vnd.ms-")
                else -> false
            }
        }
    }
}

/** One line per file with its full path, so the chat turns each into a file card. */
fun describeFound(query: String, files: List<FoundFile>): String {
    if (files.isEmpty()) {
        val what = if (query.isBlank()) "those filters" else "\"$query\""
        return "No files matching $what. Try again with fewer filters (drop the date or a word), or tell the user nothing matched."
    }
    val day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault())
    val reply = if (files.size == 1) "Here is the file I found." else "Here are the ${files.size} files I found."
    // The instruction comes first: a long result is cut at the end, and the model must not count or list files itself.
    val head = (if (files.size == 1) "Found 1 file" else "Found ${files.size} files (newest first)") +
        ". The user sees them as cards. Reply with exactly this sentence and nothing else: \"$reply\"\n"
    return head + files.joinToString("\n") { f ->
        "• ${f.name} — ${f.path} (${formatFileSize(f.size)}, ${day.format(Instant.ofEpochMilli(f.modifiedMs))}, ${f.mime})"
    }
}
