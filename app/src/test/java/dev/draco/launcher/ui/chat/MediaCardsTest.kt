package dev.draco.launcher.ui.chat

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.provider.Settings
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.agent.acp.ContentBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class MediaCardsTest {
    private val appCtx: Application get() = ApplicationProvider.getApplicationContext()

    private fun pngBase64(width: Int, height: Int, withDataPrefix: Boolean = false): String {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val out = ByteArrayOutputStream()
        assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        val encoded = Base64.getEncoder().encodeToString(out.toByteArray())
        return if (withDataPrefix) "data:image/png;base64,$encoded" else encoded
    }

    @Test
    fun resourceLinkProducesFileCardWithNameAndSizeLabel() {
        val block = ContentBlock.ResourceLink(
            uri = "file:///sdcard/Download/invoice.pdf",
            name = "invoice.pdf",
            mimeType = "application/pdf",
            size = 2048L,
        )
        val model = fileCardOf(block)
        assertEquals(
            FileCardModel(
                name = "invoice.pdf",
                sizeLabel = "2 KB",
                mime = "application/pdf",
                path = "/sdcard/Download/invoice.pdf",
            ),
            model,
        )
        assertEquals(FileKind.PDF, fileKindOf(model!!.mime))
    }

    @Test
    fun resourceLinkRejectsNetworkUriAndPathTraversal() {
        assertNull(fileCardOf(ContentBlock.ResourceLink("https://example.com/a.pdf", "a.pdf")))
        assertNull(fileCardOf(ContentBlock.ResourceLink("file:///sdcard/../etc/passwd", "passwd")))
        assertNull(fileCardOf(ContentBlock.Image("image/png", "AAAA")))
    }

    @Test
    fun missingPathReportsUnavailableWhenAllFilesGranted() {
        val missing = File(appCtx.cacheDir, "does-not-exist-12345.pdf").absolutePath
        assertEquals(
            FileAvailability.UNAVAILABLE,
            checkFileAvailability(missing, hasAllFilesAccess = true),
        )
        assertEquals(
            FileAvailability.UNAVAILABLE,
            checkFileAvailability("/sdcard/Download/missing-file.pdf", hasAllFilesAccess = true),
        )
    }

    @Test
    fun externalPathWithoutAllFilesAccessNeedsPermission() {
        assertEquals(
            FileAvailability.NEEDS_PERMISSION,
            checkFileAvailability("/sdcard/Download/invoice.pdf", hasAllFilesAccess = false),
        )
    }

    @Test
    fun existingFileIsAvailable() {
        val tmp = File.createTempFile("draco-media-", ".txt", appCtx.cacheDir)
        try {
            tmp.writeText("hello")
            assertEquals(
                FileAvailability.AVAILABLE,
                checkFileAvailability(tmp.absolutePath, hasAllFilesAccess = false),
            )
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun elevenMbBase64ReturnsTooLarge() {
        val huge = "A".repeat(11 * 1024 * 1024)
        assertEquals(ImageResult.TooLarge, decodeImage(huge))
    }

    @Test
    fun invalidBase64ReturnsInvalid() {
        assertEquals(ImageResult.Invalid, decodeImage(""))
        assertEquals(ImageResult.Invalid, decodeImage("not-valid-base64!!!"))
    }

    @Test
    fun smallPngDecodesAndLargePngDownsamplesToMaxPx() {
        val small = decodeImage(pngBase64(24, 12))
        assertTrue(small is ImageResult.Ok)
        val smallBmp = (small as ImageResult.Ok).bitmap
        assertEquals(24, smallBmp.width)
        assertEquals(12, smallBmp.height)

        val large = decodeImage(pngBase64(200, 100, withDataPrefix = true), maxPx = 50)
        assertTrue(large is ImageResult.Ok)
        val largeBmp = (large as ImageResult.Ok).bitmap
        assertTrue(largeBmp.width <= 50)
        assertTrue(largeBmp.height <= 50)
    }

    @Test
    fun pathsInTextDetectedAndUnsafePathsRejected() {
        val text = """
            Saved report to /sdcard/Download/report.pdf.
            Screenshot at `/storage/emulated/0/Pictures/shot.png`!
            Also linked file:///sdcard/Documents/summary.txt here.
            Ignore https://example.com/sdcard/notlocal.txt.
            Ignore /sdcard/.hidden/secret.txt and /storage/emulated/0/a/.cache/x.jpg.
            Ignore /sdcard/../etc/passwd and /sdcard/Download/../up.txt.
            Ignore /sdcard/ and /sdcard/Download/.
        """.trimIndent()

        val cards = extractFileCardsFromText(text)
        assertEquals(
            listOf(
                "/sdcard/Download/report.pdf",
                "/storage/emulated/0/Pictures/shot.png",
                "/sdcard/Documents/summary.txt",
            ),
            cards.map { it.path },
        )
        assertEquals("report.pdf", cards[0].name)
        assertEquals("application/pdf", cards[0].mime)
        assertEquals("shot.png", cards[1].name)
        assertEquals("image/png", cards[1].mime)
    }

    @Test
    fun openShareAndManageAccessIntentsMatchConstraints() {
        val tmp = File.createTempFile("share-test-", ".pdf", appCtx.cacheDir)
        try {
            tmp.writeText("pdf")
            val open = openFileIntent(appCtx, tmp.absolutePath, "application/pdf")
            assertNotNull(open)
            assertEquals(Intent.ACTION_VIEW, open!!.action)
            assertEquals(FILE_PROVIDER_AUTHORITY, open.data?.authority)
            assertTrue((open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            val share = shareFileIntent(appCtx, tmp.absolutePath, "application/pdf", "share.pdf")
            assertNotNull(share)
            assertEquals(Intent.ACTION_CHOOSER, share!!.action)
            val inner = IntentCompat.getParcelableExtra(share, Intent.EXTRA_INTENT, Intent::class.java)
            assertNotNull(inner)
            assertEquals(Intent.ACTION_SEND, inner!!.action)
            assertTrue((inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            val perm = manageAllFilesIntent(appCtx.packageName)
            assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, perm.action)
            assertEquals("package:${appCtx.packageName}", perm.dataString)
        } finally {
            tmp.delete()
        }
    }
}
