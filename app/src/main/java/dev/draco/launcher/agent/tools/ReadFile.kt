package dev.draco.launcher.agent.tools

import android.content.Context
import android.os.Environment
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import dev.draco.launcher.ui.chat.resolveSafeSharedPath
import java.io.File
import java.io.StringWriter
import java.util.Locale

/** Most characters read_file returns; longer files come back cut with `truncated`. */
const val READ_LIMIT = 8_000

/** PDFs bigger than this are refused before parsing. */
const val MAX_PDF_BYTES = 40L * 1024 * 1024
private const val MAX_PDF_PAGES = 30
private const val PDF_TIMEOUT_MS = 10_000L

/** Text of a PDF; [truncated] when pages, output or time ran out before the end. */
data class PdfText(val text: String, val truncated: Boolean)

sealed interface ReadResult {
    data class Text(val text: String, val truncated: Boolean) : ReadResult
    /** Not under shared storage, or under Android/, a hidden folder, `..`, or a symlink out. */
    data object Blocked : ReadResult
    data object NotFound : ReadResult
    data object NeedsPermission : ReadResult
    /** A PDF over [MAX_PDF_BYTES]. */
    data object TooLarge : ReadResult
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
    if (canonical.codePoints().anyMatch { Character.getType(it).toByte() in HIDDEN_CHAR_TYPES }) return null
    return File(canonical)
}

/** Zero-width, bidi-override and other invisible or non-printable code points. */
private val HIDDEN_CHAR_TYPES = setOf(
    Character.FORMAT, Character.CONTROL, Character.PRIVATE_USE, Character.SURROGATE, Character.UNASSIGNED,
    Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
)

/** read_file: text, markdown, csv, json and PDF text from shared storage, at most [READ_LIMIT] chars. */
class ReadFile(
    private val root: () -> File?,
    private val hasAccess: () -> Boolean,
    /** Text of a PDF, read up to about `limit` chars; null when it has none or can't be parsed. */
    private val pdfText: (File, Int) -> PdfText?,
) {
    fun read(path: String): ReadResult {
        val file = gateSharedFile(path, root()) ?: return ReadResult.Blocked
        if (!file.isFile || !file.canRead()) {
            return if (hasAccess()) ReadResult.NotFound else ReadResult.NeedsPermission
        }
        return when (file.extension.lowercase(Locale.US)) {
            in TEXT_EXTENSIONS -> {
                val text = file.bufferedReader().use { r ->
                    val buf = CharArray(READ_LIMIT + 1)
                    var n = 0
                    while (n < buf.size) {
                        val got = r.read(buf, n, buf.size - n)
                        if (got < 0) break
                        n += got
                    }
                    String(buf, 0, n)
                }
                ReadResult.Text(text.take(READ_LIMIT), truncated = text.length > READ_LIMIT)
            }
            "pdf" -> {
                if (file.length() > MAX_PDF_BYTES) return ReadResult.TooLarge
                val pdf = pdfText(file, READ_LIMIT + 1)?.takeIf { it.text.isNotBlank() }
                    ?: return ReadResult.Unsupported("no readable text")
                ReadResult.Text(pdf.text.take(READ_LIMIT), truncated = pdf.truncated || pdf.text.length > READ_LIMIT)
            }
            else -> ReadResult.Unsupported("only text, markdown, csv, json and pdf")
        }
    }

    companion object {
        private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "csv", "json", "log")

        fun create(context: Context): ReadFile {
            val app = context.applicationContext
            return ReadFile(
                root = { sharedRoot() },
                hasAccess = Environment::isExternalStorageManager,
                pdfText = { file, limit -> extractPdfText(app, file, limit) },
            )
        }
    }
}

/**
 * At most [maxPages] pages and about [limit] chars, stopping at [timeoutMs]; parse memory is 16 MB heap plus
 * up to 64 MB temp file. Null on encrypted, broken or image-only PDFs (BouncyCastle is excluded, so
 * encrypted ones throw), and when nothing was read before the deadline.
 */
internal fun extractPdfText(
    context: Context,
    file: File,
    limit: Int,
    maxPages: Int = MAX_PDF_PAGES,
    timeoutMs: Long = PDF_TIMEOUT_MS,
): PdfText? = try {
    PDFBoxResourceLoader.init(context)
    val deadlineNs = System.nanoTime() + timeoutMs * 1_000_000
    PDDocument.load(file, MemoryUsageSetting.setupMixed(16L shl 20, 64L shl 20)).use { doc ->
        if (doc.isEncrypted) return null
        val out = StringWriter()
        val stopped = try {
            BoundedStripper(limit, deadlineNs).apply { endPage = maxPages }.writeText(doc, out)
            false
        } catch (_: StopStripping) {
            true
        }
        val text = out.toString().trim().take(limit)
        if (text.isEmpty()) null else PdfText(text, truncated = stopped || doc.numberOfPages > maxPages)
    }
} catch (_: Throwable) {
    null
}

private class StopStripping : RuntimeException(null, null, false, false)

/** Throws [StopStripping] once output passes [limit] or the deadline passes; checked per page and per glyph. */
private class BoundedStripper(private val limit: Int, private val deadlineNs: Long) : PDFTextStripper() {
    private var written = 0

    private fun check() {
        if (written > limit || System.nanoTime() - deadlineNs >= 0) throw StopStripping()
    }

    override fun startPage(page: PDPage?) {
        check()
        super.startPage(page)
    }

    override fun processTextPosition(text: TextPosition?) {
        check()
        super.processTextPosition(text)
    }

    override fun writeString(text: String) {
        written += text.length
        super.writeString(text)
        check()
    }
}

/** The shared-storage root, as the media cards use it. */
internal fun sharedRoot(): File? = try {
    Environment.getExternalStorageDirectory()
} catch (_: RuntimeException) {
    null
}
