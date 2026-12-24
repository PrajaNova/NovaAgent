package com.prajanova.agent.platform.attach

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import com.prajanova.agent.host.phone.attachmentPdfText
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.runInterruptible

/**
 * Attached files: copied into the private cache, read there, and deleted when the chat is done with them.
 * Nothing here uses the network.
 */
class AttachmentStore(
    private val context: Context,
    private val io: CoroutineDispatcher,
    private val onDelete: () -> Unit = {},
) : Attachments, DocReader {
    private val dir = File(context.cacheDir, "attachments")

    /**
     * Deletes what was there before [startedAt] (this app start), except a paper scan from the last minutes: Android may
     * have stopped NovaAgent while the camera app was open, and the scan is about to be attached.
     */
    fun clearOld(startedAt: Long) {
        dir.listFiles()?.forEach {
            val age = startedAt - it.lastModified()
            if (age > if (it.name.startsWith(SCAN)) SCAN_KEEP_MS else 0L) it.deleteRecursively()
        }
    }

    /** Where the camera app should write the next paper scan. */
    fun newScan(): Uri {
        dir.mkdirs()
        return FileProvider.getUriForFile(context, "com.prajanova.agent.files", File(dir, "$SCAN${UUID.randomUUID()}.jpg"))
    }

    override suspend fun open(uri: String): AttachResult = try {
        runInterruptible(io) { import(Uri.parse(uri)) }
    } catch (e: CancellationException) {
        throw e
    } catch (_: SecurityException) {
        AttachResult.Failed(CANT_OPEN)
    } catch (_: IOException) {
        AttachResult.Failed(CANT_OPEN)
    } catch (_: RuntimeException) {
        AttachResult.Failed(CANT_OPEN) // a document provider or decoder can throw anything
    }

    private fun import(uri: Uri): AttachResult {
        val resolver = context.contentResolver
        val scan = uri.authority == "com.prajanova.agent.files"
        val name = when {
            scan -> "Scan"
            uri.path.orEmpty().startsWith("/picker") -> "Photo" // the photo picker hides the real name behind a number
            else -> displayName(uri)
        }
        val kind = kindOf(name, resolver.getType(uri)) ?: return AttachResult.Failed(UNSUPPORTED)
        val folder = File(dir, UUID.randomUUID().toString()).apply { mkdirs() }
        var kept = false
        try {
            val copy = File(folder, "original")
            val input = resolver.openInputStream(uri) ?: return AttachResult.Failed(CANT_OPEN)
            val fits = input.use { from -> copy.outputStream().use { to -> copyUpTo(MAX_BYTES, from, to) } }
            if (!fits) return AttachResult.Failed(TOO_BIG)
            val attachment = when (kind) {
                Attachment.Kind.PICTURE -> {
                    // The engine reads only plain JPEG/PNG and ignores rotation, so every picture is decoded and saved again.
                    val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(copy)) { decoder, info, _ ->
                        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                        val longest = maxOf(info.size.width, info.size.height)
                        if (longest > MAX_SIDE) {
                            decoder.setTargetSize(
                                (info.size.width * MAX_SIDE / longest).coerceAtLeast(1),
                                (info.size.height * MAX_SIDE / longest).coerceAtLeast(1),
                            )
                        }
                    }
                    copy.delete()
                    Attachment(name, kind, saveJpeg(bitmap, File(folder, "picture.jpg")))
                }
                Attachment.Kind.PDF -> try {
                    Attachment(name, kind, copy, pages = renderer(copy).use { it.pageCount })
                } catch (_: SecurityException) {
                    return AttachResult.Failed(PASSWORD)
                }
                Attachment.Kind.TEXT -> Attachment(name, kind, copy)
            }
            kept = true
            return AttachResult.Ok(attachment)
        } finally {
            if (!kept) folder.deleteRecursively()
            if (scan) dir.listFiles()?.forEach { if (it.name.startsWith(SCAN)) it.delete() }
        }
    }

    override fun delete(attachment: Attachment) {
        attachment.file.parentFile?.takeIf { it.parentFile == dir }?.deleteRecursively()
        onDelete()
    }

    override suspend fun text(attachment: Attachment): DocText? = runInterruptible(io) {
        when (attachment.kind) {
            Attachment.Kind.PICTURE -> null
            Attachment.Kind.TEXT -> {
                val text = attachment.file.bufferedReader().use { r ->
                    val buf = CharArray(MAX_CHARS + 1)
                    var n = 0
                    while (n < buf.size) {
                        val got = r.read(buf, n, buf.size - n)
                        if (got < 0) break
                        n += got
                    }
                    String(buf, 0, n)
                }
                DocText(listOf(DocPage(null, text.take(MAX_CHARS))), CUT.takeIf { text.length > MAX_CHARS })
            }
            Attachment.Kind.PDF -> {
                if (!attachment.file.isFile) throw IOException("gone")
                val pdf = attachmentPdfText(context, attachment.file, MAX_CHARS, MAX_PAGES)
                val pages = pdf?.let { splitPages(it.text) }.orEmpty()
                // A scan often carries a few stray characters (a stamp, a page number): that isn't its text.
                if (pages.sumOf { it.text.length } < MIN_CHARS_PER_PAGE * minOf(attachment.pages ?: 1, MAX_PAGES)) null
                else DocText(pages, CUT.takeIf { pdf?.truncated == true })
            }
        }
    }

    override suspend fun picture(attachment: Attachment, number: Int): File = runInterruptible(io) {
        renderer(attachment.file).use { pdf ->
            pdf.openPage(number - 1).use { page ->
                val scale = MAX_SIDE.toFloat() / maxOf(page.width, page.height)
                val bitmap = Bitmap.createBitmap(
                    (page.width * scale).toInt().coerceAtLeast(1), (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888,
                )
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                saveJpeg(bitmap, File(attachment.file.parentFile, "page.jpg"))
            }
        }
    }

    private fun renderer(file: File): PdfRenderer {
        val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        return try {
            PdfRenderer(fd)
        } catch (t: Throwable) {
            fd.close()
            throw t
        }
    }

    private fun saveJpeg(bitmap: Bitmap, to: File): File {
        to.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it) }
        bitmap.recycle()
        return to
    }

    private fun displayName(uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "File"

    companion object {
        const val MAX_BYTES = 40L * 1024 * 1024
        const val MAX_PAGES = 100
        const val MAX_CHARS = 200_000
        private const val MIN_CHARS_PER_PAGE = 20
        private const val MAX_SIDE = 2_048
        private const val JPEG_QUALITY = 92
        private const val SCAN = "scan-"
        private const val SCAN_KEEP_MS = 10 * 60_000L

        const val CANT_OPEN = "I couldn't open that file."
        const val TOO_BIG = "That file is too big. I can read files up to 40 MB."
        const val PASSWORD = "That PDF has a password, so I can't read it."
        const val UNSUPPORTED = "I can read pictures, PDFs and text files."
        const val CUT = "This file is long, so I read only the first part of it."

        private val TEXT_EXTENSIONS = setOf("txt", "md", "markdown", "csv", "json", "log")

        internal fun kindOf(name: String, mime: String?): Attachment.Kind? {
            val extension = name.substringAfterLast('.', "").lowercase()
            return when {
                mime?.startsWith("image/") == true -> Attachment.Kind.PICTURE
                mime == "application/pdf" || extension == "pdf" -> Attachment.Kind.PDF
                mime?.startsWith("text/") == true || mime == "application/json" || extension in TEXT_EXTENSIONS -> Attachment.Kind.TEXT
                else -> null
            }
        }

        private val PAGE_MARK = Regex("\u000C(\\d+)\n")

        /** Splits text marked by `extractPdfText(markPages = true)` back into its pages; empty pages are dropped. */
        internal fun splitPages(marked: String): List<DocPage> {
            val marks = PAGE_MARK.findAll(marked).toList()
            return marks.mapIndexedNotNull { i, m ->
                val text = marked.substring(m.range.last + 1, marks.getOrNull(i + 1)?.range?.first ?: marked.length).trim()
                if (text.isEmpty()) null else DocPage(m.groupValues[1].toInt(), text)
            }
        }

        /** False when [from] holds more than [max] bytes. */
        internal fun copyUpTo(max: Long, from: java.io.InputStream, to: java.io.OutputStream): Boolean {
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = from.read(buf)
                if (n < 0) return true
                total += n
                if (total > max) return false
                to.write(buf, 0, n)
            }
        }
    }
}
