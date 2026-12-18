package com.prajanova.agent.host.phone

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import java.util.concurrent.Executors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ReadFileTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root: File by lazy { tmp.newFolder("emulated0") }
    private var pdfCalls = 0

    private fun reader(access: Boolean = true, pdf: (File, Int) -> PdfText? = { _, _ -> pdfCalls++; PdfText("pdf text", false) }) =
        ReadFile(root = { root }, hasAccess = { access }, pdfText = pdf)

    private fun file(rel: String, text: String = "hello"): File =
        File(root, rel).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test fun readsTextMarkdownCsvJson() {
        for (name in listOf("a.txt", "b.md", "c.csv", "d.json")) {
            val f = file("Documents/$name", "content of $name")
            assertEquals(ReadResult.Text("content of $name", truncated = false), reader().read(f.path))
        }
    }

    @Test fun truncatesAt8000Chars() {
        val f = file("Download/big.txt", "x".repeat(9000))
        val r = reader().read(f.path) as ReadResult.Text
        assertEquals(READ_LIMIT, r.text.length)
        assertTrue(r.truncated)
        val exact = file("Download/exact.txt", "y".repeat(READ_LIMIT))
        assertFalse((reader().read(exact.path) as ReadResult.Text).truncated)
    }

    @Test fun pdfGoesThroughExtractorAndTruncates() {
        val f = file("Download/doc.pdf")
        assertEquals(ReadResult.Text("pdf text", false), reader().read(f.path))
        assertEquals(1, pdfCalls)
        val long = reader(pdf = { _, limit -> PdfText("p".repeat(limit + 1), false) }).read(f.path) as ReadResult.Text
        assertEquals(READ_LIMIT, long.text.length)
        assertTrue(long.truncated)
    }

    @Test fun pdfWithoutTextIsUnsupported() {
        val f = file("Download/scan.pdf")
        assertTrue(reader(pdf = { _, _ -> null }).read(f.path) is ReadResult.Unsupported)
    }

    @Test fun otherTypesAreUnsupported() {
        val f = file("Download/app.apk")
        assertTrue(reader().read(f.path) is ReadResult.Unsupported)
    }

    @Test fun gateRejectsAndroidFolder() {
        val f = file("Android/data/com.x/secret.txt")
        assertEquals(ReadResult.Blocked, reader().read(f.path))
    }

    @Test fun gateRejectsHiddenSegments() {
        assertEquals(ReadResult.Blocked, reader().read(file("Download/.hidden/a.txt").path))
        assertEquals(ReadResult.Blocked, reader().read(file("Download/.a.txt").path))
    }

    @Test fun gateRejectsDotDot() {
        file("Download/a.txt")
        assertEquals(ReadResult.Blocked, reader().read("${root.path}/Documents/../Download/a.txt"))
    }

    @Test fun gateRejectsOutsideRootAndRelative() {
        val outside = tmp.newFile("outside.txt").apply { writeText("secret") }
        assertEquals(ReadResult.Blocked, reader().read(outside.path))
        assertEquals(ReadResult.Blocked, reader().read("Download/a.txt"))
        assertEquals(ReadResult.Blocked, reader().read(""))
    }

    @Test fun gateRejectsSymlinkEscapingRoot() {
        val outside = tmp.newFile("target.txt").apply { writeText("secret") }
        File(root, "Download").mkdirs()
        val link = File(root, "Download/link.txt")
        Files.createSymbolicLink(link.toPath(), outside.toPath())
        assertEquals(ReadResult.Blocked, reader().read(link.path))
    }

    @Test fun symlinkInsideRootIsFine() {
        val target = file("Documents/real.txt", "inside")
        val link = File(root, "Download/link.txt").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(link.toPath(), target.toPath())
        assertEquals(ReadResult.Text("inside", false), reader().read(link.path))
    }

    @Test fun missingFileWithAccessIsNotFound() {
        assertEquals(ReadResult.NotFound, reader().read("${root.path}/Download/none.txt"))
    }

    @Test fun missingFileWithoutAccessIsNeedsPermission() {
        assertEquals(ReadResult.NeedsPermission, reader(access = false).read("${root.path}/Download/none.txt"))
    }

    @Test fun directoryIsNotFound() {
        File(root, "Download/dir.txt").mkdirs()
        assertEquals(ReadResult.NotFound, reader().read("${root.path}/Download/dir.txt"))
    }

    @Test fun pdfOver40MbIsTooLargeAndNeverParsed() {
        val f = File(root, "Download/huge.pdf").apply { parentFile!!.mkdirs() }
        RandomAccessFile(f, "rw").use { it.setLength(MAX_PDF_BYTES + 1) }
        assertEquals(ReadResult.TooLarge, reader().read(f.path))
        assertEquals(0, pdfCalls)
    }

    @Test fun pdfWithMorePagesIsFlaggedTruncated() {
        val f = file("Download/long.pdf")
        assertEquals(ReadResult.Text("short", truncated = true), reader(pdf = { _, _ -> PdfText("short", true) }).read(f.path))
    }

    private fun realPdf(pages: Int, line: String = "Hello page"): File {
        val app: Application = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(app)
        val f = File(root, "Download/real.pdf").apply { parentFile!!.mkdirs() }
        PDDocument().use { doc ->
            repeat(pages) { i ->
                val page = PDPage().also(doc::addPage)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 10f)
                    cs.newLineAtOffset(20f, 700f)
                    cs.showText("$line $i")
                    cs.endText()
                }
            }
            doc.save(f)
        }
        return f
    }

    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Test fun extractsRealPdfText() {
        val r = extractPdfText(app, realPdf(2), limit = 1000)!!
        assertTrue(r.text, "Hello page 0" in r.text && "Hello page 1" in r.text)
        assertFalse(r.truncated)
    }

    @Test fun markedPagesKeepTheirNumbersIncludingTheFirst() {
        val r = extractPdfText(app, realPdf(3), limit = 1000, markPages = true)!!
        val pages = com.prajanova.agent.platform.attach.AttachmentStore.splitPages(r.text)
        assertEquals(listOf(1 to "Hello page 0", 2 to "Hello page 1", 3 to "Hello page 2"), pages.map { it.number to it.text })
    }

    @Test fun pdfPagesBeyondMaxAreFlaggedTruncated() {
        val r = extractPdfText(app, realPdf(3), limit = 1000, maxPages = 2)!!
        assertTrue(r.text, "Hello page 1" in r.text)
        assertFalse(r.text, "Hello page 2" in r.text)
        assertTrue(r.truncated)
    }

    @Test fun pdfStripperStopsAtOutputLimit() {
        val r = extractPdfText(app, realPdf(20, "x".repeat(80)), limit = 100)!!
        assertTrue("${r.text.length}", r.text.length <= 100 + 200)
        assertTrue(r.truncated)
    }

    @Test fun pdfPastDeadlineStops() {
        assertNull(extractPdfText(app, realPdf(5), limit = 1000, timeoutMs = 0))
    }

    @Test fun gateRejectsFormatAndInvisibleCharacters() {
        for (bad in listOf("a\u200Bb.txt", "a\u202Etxt.exe", "a\uFEFFb.txt", "a\u2028b.txt", "a\uE000b.txt")) {
            val f = file("Download/$bad")
            assertNull(bad, gateSharedFile(f.path, root))
        }
        assertEquals(File(root, "Download/ok.txt").canonicalPath, gateSharedFile(file("Download/ok.txt").path, root)?.path)
    }

    @Test fun boundedPdfTextAbandonsAParseThatNeverReturns() {
        val worker = Executors.newSingleThreadExecutor()
        val start = System.nanoTime()
        val got = boundedPdfText(worker, 200) { Thread.sleep(5_000); PdfText("late", false) }
        val tookMs = (System.nanoTime() - start) / 1_000_000
        assertNull(got)
        assertTrue("took $tookMs ms", tookMs < 2_000)
        // The stuck parse was interrupted, so the single worker is free for the next read.
        assertEquals(PdfText("ok", false), boundedPdfText(worker, 2_000) { PdfText("ok", false) })
        worker.shutdownNow()
    }

    @Test fun boundedPdfTextReturnsAFastParse() {
        val worker = Executors.newSingleThreadExecutor()
        assertEquals(PdfText("hi", true), boundedPdfText(worker, 2_000) { PdfText("hi", true) })
        worker.shutdownNow()
    }
}
