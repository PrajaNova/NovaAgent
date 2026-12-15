package dev.draco.launcher.agent.tools

import android.content.Context
import android.database.Cursor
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
 * top [MAX_RESULTS]. Every path passes [gateSharedFile]. [query] returns rows in [PROJECTION] order.
 */
class FindFiles(
    private val root: () -> File?,
    private val hasAccess: () -> Boolean,
    private val query: (String) -> Cursor?,
) {
    fun find(name: String, folder: String?, kind: String?): FindResult {
        if (!hasAccess()) return FindResult.NeedsPermission
        val base = root() ?: return FindResult.Found(emptyList())
        val folders = if (folder == null) FOLDERS else FOLDERS.filter { it.equals(folder, ignoreCase = true) }
        val out = ArrayList<FoundFile>()
        query(name)?.use { c ->
            var scanned = 0
            while (out.size < MAX_RESULTS && scanned++ < MAX_SCANNED && c.moveToNext()) {
                val display = c.getString(0) ?: continue
                val rel = c.getString(1)?.trimEnd('/') ?: continue
                val mime = c.getString(4).orEmpty()
                if (!display.contains(name, ignoreCase = true)) continue
                if (folders.none { rel.substringBefore('/').equals(it, ignoreCase = true) }) continue
                if (kind != null && !kindMatches(kind, mime)) continue
                val file = gateSharedFile("${base.path}/$rel/$display", base) ?: continue
                out += FoundFile(display, file.path, c.getLong(2), c.getLong(3) * 1000, mime)
            }
        }
        return FindResult.Found(out)
    }

    companion object {
        val FOLDERS = listOf("Download", "Documents", "Pictures", "DCIM", "Music", "Movies")
        val KINDS = listOf("pdf", "image", "video", "audio", "doc")
        val PROJECTION = arrayOf(
            MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.SIZE,
            MediaColumns.DATE_MODIFIED, MediaColumns.MIME_TYPE,
        )
        private const val MAX_RESULTS = 10
        private const val MAX_SCANNED = 500

        fun create(context: Context): FindFiles {
            val resolver = context.applicationContext.contentResolver
            return FindFiles(
                root = { sharedRoot() },
                hasAccess = Environment::isExternalStorageManager,
                query = { name ->
                    val like = "%" + name.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
                    resolver.query(
                        MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                        PROJECTION,
                        "${MediaColumns.DISPLAY_NAME} LIKE ? ESCAPE '\\'",
                        arrayOf(like),
                        "${MediaColumns.DATE_MODIFIED} DESC",
                    )
                },
            )
        }

        private fun kindMatches(kind: String, mime: String): Boolean {
            val m = mime.lowercase(Locale.US)
            return when (kind.lowercase(Locale.US)) {
                "pdf" -> m == "application/pdf"
                "image" -> m.startsWith("image/")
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
    if (files.isEmpty()) return "No files matching \"$query\""
    val day = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH).withZone(ZoneId.systemDefault())
    val head = if (files.size == 1) "Found 1 file:" else "Found ${files.size} files (newest first):"
    return head + files.joinToString("") { f ->
        "\n• ${f.name} — ${f.path} (${formatFileSize(f.size)}, ${day.format(Instant.ofEpochMilli(f.modifiedMs))}, ${f.mime})"
    }
}
