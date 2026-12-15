package dev.draco.launcher.agent.tools

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

    private fun reader(access: Boolean = true, pdf: (File, Int) -> String? = { _, _ -> pdfCalls++; "pdf text" }) =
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
        val long = reader(pdf = { _, limit -> "p".repeat(limit + 1) }).read(f.path) as ReadResult.Text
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
}
