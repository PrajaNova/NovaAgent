package dev.draco.launcher.agent.tools

import android.content.Context
import android.os.Environment
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import dev.draco.launcher.ui.chat.resolveSafeSharedPath
import java.io.File
import java.util.Locale

/** Most characters read_file returns; longer files come back cut with `truncated`. */
const val READ_LIMIT = 8_000

sealed interface ReadResult {
    data class Text(val text: String, val truncated: Boolean) : ReadResult
    /** Not under shared storage, or under Android/, a hidden folder, `..`, or a symlink out. */
    data object Blocked : ReadResult
    data object NotFound : ReadResult
    data object NeedsPermission : ReadResult
    data class Unsupported(val reason: String) : ReadResult
}

/**
 * The media-card shared-storage gate ([resolveSafeSharedPath]: absolute, no hidden or `..` segments,
 * canonical path inside [root]) plus no `Android/` segment (other apps' data). Returns the canonical file.
 */
// ponytail: rejects any segment named Android, not just the top one; widen if users keep folders called that.
internal fun gateSharedFile(path: String, root: File?): File? {
    val canonical = resolveSafeSharedPath(path, root) ?: return null
    if (canonical.split('/').any { it.equals("Android", ignoreCase = true) }) return null
    return File(canonical)
}

/** read_file: text, markdown, csv, json and PDF text from shared storage, at most [READ_LIMIT] chars. */
class ReadFile(
    private val root: () -> File?,
    private val hasAccess: () -> Boolean,
    /** Text of a PDF, read up to about `limit` chars; null when it has none or can't be parsed. */
    private val pdfText: (File, Int) -> String?,
) {
    fun read(path: String): ReadResult {
        val file = gateSharedFile(path, root()) ?: return ReadResult.Blocked
        if (!file.isFile || !file.canRead()) {
            return if (hasAccess()) ReadResult.NotFound else ReadResult.NeedsPermission
        }
        val ext = file.extension.lowercase(Locale.US)
        val text = when (ext) {
            in TEXT_EXTENSIONS -> file.bufferedReader().use { r ->
                val buf = CharArray(READ_LIMIT + 1)
                var n = 0
                while (n < buf.size) {
                    val got = r.read(buf, n, buf.size - n)
                    if (got < 0) break
                    n += got
                }
                String(buf, 0, n)
            }
            "pdf" -> pdfText(file, READ_LIMIT + 1)?.takeIf { it.isNotBlank() }
                ?: return ReadResult.Unsupported("no readable text")
            else -> return ReadResult.Unsupported("only text, markdown, csv, json and pdf")
        }
        return ReadResult.Text(text.take(READ_LIMIT), truncated = text.length > READ_LIMIT)
    }

    companion object {
        private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "csv", "json", "log")
        private const val MAX_PDF_PAGES = 30

        fun create(context: Context): ReadFile {
            val app = context.applicationContext
            return ReadFile(
                root = { sharedRoot() },
                hasAccess = Environment::isExternalStorageManager,
                pdfText = { file, limit -> pdfText(app, file, limit) },
            )
        }

        /** Null on encrypted, broken or image-only PDFs (BouncyCastle is excluded, so encrypted ones throw). */
        private fun pdfText(context: Context, file: File, limit: Int): String? = try {
            PDFBoxResourceLoader.init(context)
            PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                if (doc.isEncrypted) return null
                PDFTextStripper().apply { endPage = MAX_PDF_PAGES }.getText(doc).trim().take(limit)
            }
        } catch (_: Throwable) {
            null
        }
    }
}

/** The shared-storage root, as the media cards use it. */
internal fun sharedRoot(): File? = try {
    Environment.getExternalStorageDirectory()
} catch (_: RuntimeException) {
    null
}
