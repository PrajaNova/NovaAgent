package com.prajanova.agent.agent.tools

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import com.prajanova.agent.agent.ParamSpec
import com.prajanova.agent.agent.ParamType
import com.prajanova.agent.agent.Risk
import com.prajanova.agent.agent.ToolCall
import com.prajanova.agent.agent.ToolSpec
import com.prajanova.agent.agent.exec.PreparedStep
import com.prajanova.agent.agent.exec.ToolTexts
import com.prajanova.agent.ui.chat.formatFileSize
import java.io.File
import java.net.URLConnection
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.withContext

/**
 * delete_files: finds files like find_files does, then moves them to the system trash (recoverable) after a
 * tap-only confirm card that states the exact count and size. Needs a kind or words, so "delete files" alone
 * never matches everything. At most [MAX_DELETE] files per call.
 */
object DeleteFilesTool : AgentTool {
    const val MAX_DELETE = FindFiles.MAX_SCANNED

    override val spec = ToolSpec(
        "delete_files",
        "Delete (move to trash) the user's files, photos or screenshots that match. Always asks the user first. " +
            "Give a kind (e.g. screenshot) or words from the name.",
        listOf(
            str("query", "Words from the name", false),
            enumP("folder", "Only this folder; leave out unless the user names it", FindFiles.FOLDERS, false),
            enumP("kind", "Kind of file", FindFiles.KINDS, false),
            enumP("period", "Modified period", FindWindow.PERIODS, false),
            str("date", "Exact day, yyyy-MM-dd", false),
        ),
        Risk.CONFIRM,
    )
    override val triggers = words("delete", "remove", "clear", "trash", "erase", "clean")

    override suspend fun prepare(call: ToolCall, env: ToolEnv, now: LocalDateTime): PreparedStep {
        val query = call.args["query"].orEmpty().trim()
        val kind = call.args["kind"]
        if (query.isEmpty() && kind == null) return PreparedStep.Unavailable(ToolTexts.DELETE_NEEDS_FILTER)
        val window = FindWindow.resolve(call.args["period"], call.args["date"], now, ZoneId.systemDefault())
            ?: return PreparedStep.Unavailable(ToolTexts.BAD_FIND_DATE)
        val found = withContext(env.io) {
            env.findFiles.find(query, call.args["folder"], kind, window.sinceMs, window.untilMs, MAX_DELETE, MAX_DELETE)
        }
        val all = when (found) {
            FindResult.NeedsPermission ->
                return PreparedStep.Unavailable(ToolTexts.NEED_ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE)
            is FindResult.Found -> found.files
        }
        if (all.isEmpty()) return PreparedStep.Unavailable(ToolTexts.NOTHING_TO_DELETE)
        // Android's trash only covers photos, videos and audio; other files can't be moved to it.
        val files = all.filter { trashable(it.mime) }
        if (files.isEmpty()) return PreparedStep.Unavailable(ToolTexts.ONLY_MEDIA_TRASH)
        val what = listOfNotNull(kind?.let { it + "s" }, query.ifEmpty { null }, call.args["date"] ?: call.args["period"]?.replace('_', ' '))
            .joinToString(" ").ifEmpty { "files" }
        return PreparedStep.Ready(
            ToolTexts.deleteDesc(files.size, formatFileSize(files.sumOf { it.size }), what),
            needsConfirm = true,
        ) {
            val moved = withContext(env.io) { env.trash(files.map { File(it.path) }) }
            ToolTexts.deleted(moved, files.size)
        }
    }
}

internal fun trashable(mime: String) = mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")

/** Moves files to MediaStore's trash (kept about 30 days) rather than deleting them for good. */
object TrashFiles {
    fun create(context: Context): (List<File>) -> Int {
        val resolver = context.applicationContext.contentResolver
        return { files ->
            val vol = MediaStore.VOLUME_EXTERNAL_PRIMARY
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_TRASHED, 1) }
            files.count { f ->
                try {
                    // Trashing only works through the specific collection, not the generic Files one.
                    val uri = when (URLConnection.guessContentTypeFromName(f.name)?.substringBefore('/')) {
                        "image" -> MediaStore.Images.Media.getContentUri(vol)
                        "video" -> MediaStore.Video.Media.getContentUri(vol)
                        "audio" -> MediaStore.Audio.Media.getContentUri(vol)
                        else -> return@count false
                    }
                    // The move into the trash is only allowed on one item, so look its id up first.
                    val id = resolver.query(uri, arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.DATA} = ?", arrayOf(f.path), null)
                        ?.use { c -> if (c.moveToFirst()) c.getLong(0) else null } ?: return@count false
                    resolver.update(ContentUris.withAppendedId(uri, id), values, null, null) > 0
                } catch (e: Exception) {
                    android.util.Log.w("NovaTrash", "trash failed for ${f.name}", e)
                    false
                }
            }
        }
    }
}
