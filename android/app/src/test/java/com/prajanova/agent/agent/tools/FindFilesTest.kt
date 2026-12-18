package com.prajanova.agent.agent.tools

import android.database.MatrixCursor
import android.provider.MediaStore.MediaColumns
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class FindFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val root: File by lazy { tmp.newFolder("emulated0") }

    /** Fake MediaStore Files rows: name, relative path, size, modified (s), mime. Already newest first. */
    private fun cursor(vararg rows: Array<Any?>): MatrixCursor =
        MatrixCursor(FindFiles.PROJECTION).apply { rows.forEach { addRow(it) } }

    private fun row(name: String, rel: String, modified: Long, mime: String, size: Long = 100L) =
        arrayOf<Any?>(name, rel, size, modified, mime)

    private var lastSelection: String? = null
    private var lastArgs: List<String> = emptyList()

    private fun finder(access: Boolean = true, rows: () -> MatrixCursor) =
        FindFiles(root = { root }, hasAccess = { access }, query = { sel, args -> lastSelection = sel; lastArgs = args.toList(); rows() })

    private fun found(r: FindResult) = (r as FindResult.Found).files

    @Test fun matchesNameCaseInsensitiveNewestFirst() {
        val f = finder {
            cursor(
                row("Invoice-Dec.pdf", "Download/", 300, "application/pdf"),
                row("notes.txt", "Documents/", 200, "text/plain"),
                row("old invoice.PDF", "Documents/Work/", 100, "application/pdf"),
            )
        }
        val files = found(f.find("INVOICE", null, null))
        assertEquals(listOf("Invoice-Dec.pdf", "old invoice.PDF"), files.map { it.name })
        assertEquals("${root.canonicalPath}/Download/Invoice-Dec.pdf", files[0].path)
        assertEquals(300_000L, files[0].modifiedMs)
        assertEquals("application/pdf", files[0].mime)
        assertEquals("%INVOICE%", lastArgs.first())
    }

    @Test fun everyQueryWordMustAppearInTheNameWhateverTheSeparator() {
        val f = finder {
            cursor(
                row("Screenshot_20261216_095613_Sky Go.jpg", "DCIM/Screenshots/", 9, "image/jpeg"),
                row("Screenshot_20261216_090000_Chrome.jpg", "DCIM/Screenshots/", 8, "image/jpeg"),
                row("sky_go_guide.png", "Pictures/", 7, "image/png"),
                row("Sky_News.png", "Pictures/", 6, "image/png"),
            )
        }
        assertEquals(
            listOf("Screenshot_20261216_095613_Sky Go.jpg", "sky_go_guide.png"),
            found(f.find("sky go", null, null)).map { it.name },
        )
        // One LIKE per word, so the database narrows rows before the code checks them.
        assertEquals(listOf("%sky%", "%go%"), lastArgs.take(2))
    }

    @Test fun sinceAndUntilKeepOnlyFilesModifiedInThatWindow() {
        val rows = {
            cursor(
                row("c.jpg", "DCIM/Camera/", 300, "image/jpeg"),
                row("b.jpg", "DCIM/Camera/", 200, "image/jpeg"),
                row("a.jpg", "DCIM/Camera/", 100, "image/jpeg"),
            )
        }
        assertEquals(listOf("c.jpg", "b.jpg"), found(finder(rows = rows).find("", null, null, sinceMs = 150_000)).map { it.name })
        assertEquals(listOf("b.jpg"), found(finder(rows = rows).find("", null, null, sinceMs = 150_000, untilMs = 250_000)).map { it.name })
        assertEquals(emptyList<String>(), found(finder(rows = rows).find("", null, null, sinceMs = 400_000)).map { it.name })
        // The window also reaches the query (seconds), so older files can't crowd out the scan.
        finder(rows = rows).find("", null, null, sinceMs = 150_000)
        assertTrue(lastSelection!!.contains("date_modified >= ?", ignoreCase = true))
        assertTrue(lastArgs.contains("150"))
    }

    @Test fun limitCapsTheResults() {
        val rows = {
            cursor(
                row("c.jpg", "DCIM/Camera/", 3, "image/jpeg"),
                row("b.jpg", "DCIM/Camera/", 2, "image/jpeg"),
                row("a.jpg", "DCIM/Camera/", 1, "image/jpeg"),
            )
        }
        assertEquals(listOf("c.jpg"), found(finder(rows = rows).find("", null, null, limit = 1)).map { it.name })
        assertEquals(3, found(finder(rows = rows).find("", null, null, limit = 99)).size)
    }

    @Test fun kindFilter() {
        val rows = {
            cursor(
                row("trip.jpg", "DCIM/Camera/", 5, "image/jpeg"),
                row("trip.mp4", "DCIM/Camera/", 4, "video/mp4"),
                row("trip.pdf", "Download/", 3, "application/pdf"),
                row("trip.mp3", "Music/", 2, "audio/mpeg"),
                row("trip.docx", "Documents/", 1, "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
            )
        }
        assertEquals(listOf("trip.jpg"), found(finder(rows = rows).find("trip", null, "image")).map { it.name })
        assertEquals(listOf("trip.mp4"), found(finder(rows = rows).find("trip", null, "video")).map { it.name })
        assertEquals(listOf("trip.pdf"), found(finder(rows = rows).find("trip", null, "pdf")).map { it.name })
        assertEquals(listOf("trip.mp3"), found(finder(rows = rows).find("trip", null, "audio")).map { it.name })
        assertEquals(listOf("trip.pdf", "trip.docx"), found(finder(rows = rows).find("trip", null, "doc")).map { it.name })
    }

    @Test fun blankQueryListsNewestOfThatKind() {
        val f = finder {
            cursor(
                row("IMG_2.jpg", "DCIM/Camera/", 9, "image/jpeg"),
                row("song.mp3", "Music/", 8, "audio/mpeg"),
                row("IMG_1.png", "Pictures/", 7, "image/png"),
            )
        }
        assertEquals(listOf("IMG_2.jpg", "IMG_1.png"), found(f.find("", null, "image")).map { it.name })
        assertEquals("%%", lastArgs.first())
    }

    @Test fun screenshotKindMatchesScreenshotFoldersAndNames() {
        val f = finder {
            cursor(
                row("Screenshot_20261215.jpg", "DCIM/Screenshots/", 9, "image/jpeg"),
                row("IMG_1.jpg", "DCIM/Camera/", 8, "image/jpeg"),
                row("Screenshot_x.png", "Pictures/", 7, "image/png"),
                row("shot.png", "Pictures/Screenshots/", 6, "image/png"),
            )
        }
        assertEquals(
            listOf("Screenshot_20261215.jpg", "Screenshot_x.png", "shot.png"),
            found(f.find("", null, "screenshot")).map { it.name },
        )
    }

    @Test fun kindIsPushedIntoTheQuerySoOlderMatchesAreReached() {
        finder { cursor() }.find("", null, "pdf")
        assertTrue(lastSelection!!, "${MediaColumns.MIME_TYPE} = ?" in lastSelection!!)
        assertTrue(lastArgs.toString(), "application/pdf" in lastArgs)
        finder { cursor() }.find("", null, "image")
        assertTrue(lastSelection!!, "${MediaColumns.MIME_TYPE} LIKE ?" in lastSelection!!)
        assertTrue(lastArgs.toString(), "image/%" in lastArgs)
    }

    @Test fun folderFilterIsCaseInsensitive() {
        val f = finder {
            cursor(row("a.txt", "Download/", 2, "text/plain"), row("a.txt", "Documents/", 1, "text/plain"))
        }
        val files = found(f.find("a", "documents", null))
        assertEquals(listOf("${root.canonicalPath}/Documents/a.txt"), files.map { it.path })
    }

    @Test fun excludesAndroidHiddenAndOtherFolders() {
        val f = finder {
            cursor(
                row("a.txt", "Android/data/com.x/", 9, "text/plain"),
                row("a.txt", "Download/.secret/", 8, "text/plain"),
                row(".a.txt", "Download/", 7, "text/plain"),
                row("a.txt", "WhatsApp/Media/", 6, "text/plain"),
                row("a.txt", "Download/../Android/", 5, "text/plain"),
                row("a.txt", "Download/", 4, "text/plain"),
            )
        }
        assertEquals(listOf("${root.canonicalPath}/Download/a.txt"), found(f.find("a", null, null)).map { it.path })
    }

    @Test fun symlinkedFolderLeavingRootIsDropped() {
        val outside = tmp.newFolder("outside").apply { File(this, "a.txt").writeText("x") }
        File(root, "Download").mkdirs()
        Files.createSymbolicLink(File(root, "Download/link").toPath(), outside.toPath())
        val f = finder { cursor(row("a.txt", "Download/link/", 1, "text/plain")) }
        assertTrue(found(f.find("a", null, null)).isEmpty())
    }

    @Test fun capsAtTen() {
        val f = finder { cursor(*Array(25) { row("f$it.txt", "Download/", 100L - it, "text/plain") }) }
        assertEquals(10, found(f.find("f", null, null)).size)
    }

    @Test fun missingAccessIsNeedsPermission() {
        var queried = false
        val f = FindFiles(root = { root }, hasAccess = { false }, query = { _, _ -> queried = true; null })
        assertEquals(FindResult.NeedsPermission, f.find("x", null, null))
        assertEquals(false, queried)
    }

    @Test fun nullCursorIsEmpty() {
        val f = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> null })
        assertEquals(FindResult.Found(emptyList()), f.find("x", null, null))
    }

    @Test fun describeListsFullPathsSoTheyBecomeFileCards() {
        val text = describeFound(
            "invoice",
            listOf(FoundFile("a.pdf", "/storage/emulated/0/Download/a.pdf", 2048, 0L, "application/pdf")),
        )
        assertTrue(text, "/storage/emulated/0/Download/a.pdf" in text)
        assertTrue(text, "2 KB" in text)
        assertTrue(describeFound("zzz", emptyList()).contains("No files"))
    }

    @Test fun projectionIsTheColumnsRowsUse() {
        assertEquals(
            listOf(MediaColumns.DISPLAY_NAME, MediaColumns.RELATIVE_PATH, MediaColumns.SIZE, MediaColumns.DATE_MODIFIED, MediaColumns.MIME_TYPE),
            FindFiles.PROJECTION.toList(),
        )
    }

    @Test fun selectionPushesFoldersAndMimeIntoTheQuery() {
        finder { cursor() }.find("a_b%", null, null)
        val sel = lastSelection!!
        assertTrue(sel, "${MediaColumns.MIME_TYPE} IS NOT NULL" in sel)
        assertEquals(6, Regex("${MediaColumns.RELATIVE_PATH} LIKE \\?").findAll(sel).count())
        assertEquals(
            listOf("%a\\_b\\%%") + FindFiles.FOLDERS.map { "$it/%" },
            lastArgs,
        )
        finder { cursor() }.find("a", "documents", null)
        assertEquals(listOf("%a%", "Documents/%"), lastArgs)
    }

    @Test fun unknownFolderRunsNoQuery() {
        var queried = false
        val f = FindFiles(root = { root }, hasAccess = { true }, query = { _, _ -> queried = true; null })
        assertEquals(FindResult.Found(emptyList()), f.find("a", "WhatsApp", null))
        assertEquals(false, queried)
    }
}
