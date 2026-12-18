package com.prajanova.agent.agent.tools

import android.content.ContentValues
import android.content.Context
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.util.Locale

enum class FileKind(val ext: String, val mime: String) {
    TXT("txt", "text/plain"),
    MD("md", "text/markdown"),
    PDF("pdf", "application/pdf"),
}

/** Content longer than this is refused, so a stray loop can't write a huge file. */
const val MAX_FILE_CONTENT = 50_000

sealed interface CreateResult {
    /** [path] is the absolute shared-storage path, for an open_file follow-up. */
    data class Saved(val displayName: String, val location: String, val path: String) : CreateResult
    object Failed : CreateResult
}

/** Writes a new file to a visible folder. The real impl uses MediaStore; tests fake it. */
interface FileCreator {
    fun create(name: String, kind: FileKind, content: String): CreateResult

    companion object {
        /** Where created files land, shown to the user and used for the open_file path. */
        const val FOLDER = "Documents/NovaAgent"
        fun create(context: Context): FileCreator = AndroidFileCreator(context.applicationContext)
    }
}

fun fileKind(word: String): FileKind = when (word.trim().lowercase(Locale.US)) {
    "md", "markdown" -> FileKind.MD
    "pdf" -> FileKind.PDF
    else -> FileKind.TXT
}

fun contentTooLong(content: String): Boolean = content.length > MAX_FILE_CONTENT

/** A safe file name ending in the kind's extension: no path, no traversal, no odd characters. */
fun sanitizeFileName(name: String, kind: FileKind): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\')
        .filter { it.isLetterOrDigit() || it == ' ' || it == '.' || it == '_' || it == '-' }
        .trim()
    val withoutExt = if (base.endsWith(".${kind.ext}", ignoreCase = true)) {
        base.dropLast(kind.ext.length + 1)
    } else {
        base
    }
    val cleaned = withoutExt.trim(' ', '.').take(80).ifBlank { "file" }
    return "$cleaned.${kind.ext}"
}

/** [name] if free, else "stem-2.ext", "stem-3.ext"… using [exists] to probe the folder. */
fun uniqueFileName(name: String, exists: (String) -> Boolean): String {
    if (!exists(name)) return name
    val dot = name.lastIndexOf('.')
    val stem = if (dot >= 0) name.substring(0, dot) else name
    val ext = if (dot >= 0) name.substring(dot) else ""
    var n = 2
    while (exists("$stem-$n$ext")) n++
    return "$stem-$n$ext"
}

/** Splits [content] into pages of lines, wrapping on word boundaries and keeping explicit line breaks. */
fun paginatePdf(content: String, charsPerLine: Int, linesPerPage: Int): List<List<String>> {
    val lines = content.split('\n').flatMap { wrap(it, charsPerLine) }
    return if (lines.isEmpty()) listOf(emptyList()) else lines.chunked(linesPerPage)
}

private fun wrap(line: String, charsPerLine: Int): List<String> {
    if (line.length <= charsPerLine) return listOf(line)
    val out = mutableListOf<String>()
    val sb = StringBuilder()
    for (word in line.split(' ')) {
        val piece = if (sb.isEmpty()) word else " $word"
        when {
            sb.length + piece.length <= charsPerLine -> sb.append(piece)
            else -> {
                if (sb.isNotEmpty()) { out.add(sb.toString()); sb.clear() }
                if (word.length <= charsPerLine) {
                    sb.append(word)
                } else {
                    word.chunked(charsPerLine).forEach { if (it.length == charsPerLine) out.add(it) else sb.append(it) }
                }
            }
        }
    }
    if (sb.isNotEmpty()) out.add(sb.toString())
    return out
}

private class AndroidFileCreator(private val ctx: Context) : FileCreator {
    override fun create(name: String, kind: FileKind, content: String): CreateResult {
        val safe = sanitizeFileName(name, kind)
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), "NovaAgent")
        val finalName = uniqueFileName(safe) { File(dir, it).exists() }
        val bytes = if (kind == FileKind.PDF) renderPdf(content) else content.toByteArray()
        return try {
            val uri = insert(finalName, kind) ?: return CreateResult.Failed
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return CreateResult.Failed
            CreateResult.Saved(finalName, FileCreator.FOLDER, File(dir, finalName).absolutePath)
        } catch (_: Exception) {
            CreateResult.Failed
        }
    }

    private fun insert(name: String, kind: FileKind): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, FileCreator.FOLDER)
        }
        return ctx.contentResolver.insert(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
    }

    private fun renderPdf(content: String): ByteArray {
        val doc = PdfDocument()
        val paint = Paint().apply { textSize = 12f }
        val lineHeight = 18
        val margin = 40
        val pageWidth = 595 // A4 at 72dpi
        val pageHeight = 842
        val charsPerLine = ((pageWidth - 2 * margin) / paint.measureText("M")).toInt().coerceAtLeast(10)
        val linesPerPage = ((pageHeight - 2 * margin) / lineHeight).coerceAtLeast(1)
        paginatePdf(content, charsPerLine, linesPerPage).forEachIndexed { i, lines ->
            val info = PdfDocument.PageInfo.Builder(pageWidth, pageHeight, i + 1).create()
            val page = doc.startPage(info)
            var y = margin + lineHeight
            for (line in lines) {
                page.canvas.drawText(line, margin.toFloat(), y.toFloat(), paint)
                y += lineHeight
            }
            doc.finishPage(page)
        }
        return java.io.ByteArrayOutputStream().use { doc.writeTo(it); doc.close(); it.toByteArray() }
    }
}
