package dev.draco.launcher.ui.chat

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.test.core.app.ApplicationProvider
import dev.draco.launcher.agent.acp.ContentBlock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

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

    private fun writePngFile(file: File, width: Int, height: Int) {
        file.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        file.outputStream().use { out ->
            assertTrue(bmp.compress(Bitmap.CompressFormat.PNG, 100, out))
        }
    }

    private fun externalDir(sub: String = "Download"): File =
        File(Environment.getExternalStorageDirectory(), sub).apply { mkdirs() }

    @Test
    fun resourceLinkAndResourceProduceFileCardsAndRejectUnsafeUris() {
        val link = ContentBlock.ResourceLink(
            uri = "file:///sdcard/Download/invoice.pdf",
            name = "invoice.pdf",
            mimeType = "application/pdf",
            size = 2048L,
        )
        val model = fileCardOf(link)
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

        val resource = ContentBlock.Resource(
            uri = "file:///storage/emulated/0/Documents/notes.txt",
            mimeType = "text/plain",
            text = "hello",
        )
        assertEquals(
            FileCardModel(
                name = "notes.txt",
                sizeLabel = "",
                mime = "text/plain",
                path = "/storage/emulated/0/Documents/notes.txt",
            ),
            fileCardOf(resource),
        )
    }

    @Test
    fun unsafeUrisAndPrivatePathsRejectedEverywhere() {
        val cacheFile = File.createTempFile("priv-cache-", ".txt", appCtx.cacheDir).apply { writeText("secret") }
        val filesFile = File.createTempFile("priv-files-", ".txt", appCtx.filesDir).apply { writeText("secret") }
        try {
            val unsafeInputs = listOf(
                "https://example.com/a.pdf",
                "content://media/external/file/1",
                "file://evil.com/sdcard/a.pdf",
                "file://localhost/sdcard/a.pdf",
                "file://evil.com/sdcard/my file.pdf",
                "file:///sdcard/../etc/passwd",
                "file:///sdcard/%2e%2e/etc/passwd",
                "file:///sdcard/%2E%2E/my file.pdf",
                "file:///sdcard/.ssh/id_rsa",
                "file:///storage/emulated/0/a/.hidden/x.txt",
                "file:///sdcard/a\u0000b.txt",
                "file:///sdcard/a\u0000 b.txt",
                "file://${cacheFile.absolutePath}",
                "file://${filesFile.absolutePath}",
            )
            for (uri in unsafeInputs) {
                assertNull("ResourceLink should reject $uri", fileCardOf(ContentBlock.ResourceLink(uri, "x")))
                assertNull("Resource should reject $uri", fileCardOf(ContentBlock.Resource(uri)))
            }
            assertNull(fileCardOf(ContentBlock.Image("image/png", "AAAA")))

            val unsafePaths = listOf(
                cacheFile.absolutePath,
                filesFile.absolutePath,
                "/sdcard/.ssh/id_rsa",
                "/storage/emulated/0/Download/.hidden.txt",
                "/sdcard/../etc/passwd",
                "/sdcard/%2e%2e/etc/passwd",
                "/sdcard/a\u0000b.txt",
            )
            for (path in unsafePaths) {
                assertEquals(
                    "checkFileAvailability should reject $path",
                    FileAvailability.UNAVAILABLE,
                    checkFileAvailability(path, hasAllFilesAccess = true),
                )
                assertEquals(
                    "decodeImageFile should reject $path",
                    ImageResult.Invalid,
                    decodeImageFile(path),
                )
                assertNull("openFileIntent should reject $path", openFileIntent(appCtx, path, "text/plain"))
                assertNull("shareFileIntent should reject $path", shareFileIntent(appCtx, path, "text/plain", "x"))
            }
        } finally {
            cacheFile.delete()
            filesFile.delete()
        }
    }

    @Test
    fun missingPathReportsUnavailableWhenAllFilesGranted() {
        val missing = File(externalDir(), "does-not-exist-12345.pdf").absolutePath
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
    fun existingExternalFileIsAvailableAndNoMainThreadSizeProbe() {
        val tmp = File(externalDir(), "draco-media-test.txt")
        try {
            tmp.writeText("hello")
            assertEquals(
                FileAvailability.AVAILABLE,
                checkFileAvailability(tmp.absolutePath, hasAllFilesAccess = false),
            )
            // fileCardOf must not probe disk size on caller thread when size is absent.
            val model = fileCardOf(ContentBlock.ResourceLink("file://${tmp.absolutePath}", "draco-media-test.txt"))
            assertNotNull(model)
            assertEquals("", model!!.sizeLabel)
        } finally {
            tmp.delete()
        }
    }

    @Test
    fun symlinksLeavingSharedStorageOrPointingToDotFolderAreRejected() {
        val extDir = externalDir()
        val cacheTarget = File(appCtx.cacheDir, "symlink-secret.png")
        val dotTarget = File(extDir, ".hidden/secret.png")
        val outLink = File(extDir, "escape-link.png")
        val dotLink = File(extDir, "dot-link.png")
        try {
            writePngFile(cacheTarget, 16, 16)
            writePngFile(dotTarget, 16, 16)
            Files.deleteIfExists(outLink.toPath())
            Files.deleteIfExists(dotLink.toPath())
            Files.createSymbolicLink(outLink.toPath(), cacheTarget.toPath())
            Files.createSymbolicLink(dotLink.toPath(), dotTarget.toPath())

            for (bad in listOf(outLink, dotLink)) {
                assertNull(fileCardOf(ContentBlock.ResourceLink("file://${bad.absolutePath}", bad.name)))
                assertNull(fileCardOf(ContentBlock.Resource("file://${bad.absolutePath}")))
                assertEquals(FileAvailability.UNAVAILABLE, checkFileAvailability(bad.absolutePath, hasAllFilesAccess = true))
                assertEquals(ImageResult.Invalid, decodeImageFile(bad.absolutePath))
                assertNull(openFileIntent(appCtx, bad.absolutePath, "image/png"))
                assertNull(shareFileIntent(appCtx, bad.absolutePath, "image/png", bad.name))
            }
        } finally {
            Files.deleteIfExists(outLink.toPath())
            Files.deleteIfExists(dotLink.toPath())
            cacheTarget.delete()
            dotTarget.delete()
            dotTarget.parentFile?.delete()
        }

        // Also test the canonical-path gate with a fake resolver escaping /sdcard -> private app files.
        assertNull(
            resolveSafeSharedPath(
                path = "/sdcard/Download/link.pdf",
                canonicalize = { "/data/user/0/dev.draco.launcher/files/secret.pdf" },
            ),
        )
    }

    @Test
    fun decodeImageFileDecodesAndDownsamplesExternalImageAndRejectsPrivate() {
        val extImg = File(externalDir("Pictures"), "sample-decode.png")
        val cacheImg = File(appCtx.cacheDir, "private-decode.png")
        try {
            writePngFile(extImg, 200, 100)
            writePngFile(cacheImg, 24, 24)

            val ok = decodeImageFile(extImg.absolutePath, maxPx = 50)
            assertTrue(ok is ImageResult.Ok)
            val bmp = (ok as ImageResult.Ok).bitmap
            assertTrue(bmp.width <= 50)
            assertTrue(bmp.height <= 50)

            assertEquals(ImageResult.Invalid, decodeImageFile(cacheImg.absolutePath))
        } finally {
            extImg.delete()
            cacheImg.delete()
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
        assertEquals(ImageResult.Invalid, decodeImage("   \n\t  "))
        assertEquals(ImageResult.Invalid, decodeImage("a"))
        assertEquals(ImageResult.Invalid, decodeImage("ab=cd"))
    }

    @Test
    fun smallPngDecodesWithWhitespaceAndLargePngDownsamplesToMaxPx() {
        val raw = pngBase64(24, 12)
        val wrapped = raw.chunked(12).joinToString("\n ")
        val small = decodeImage(wrapped)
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
            Ignore https://example.com/?p=/sdcard/queryparam.txt.
            Ignore /sdcard/.hidden/secret.txt and /storage/emulated/0/a/.cache/x.jpg.
            Ignore /sdcard/../etc/passwd and /sdcard/Download/../up.txt.
            Ignore /sdcard/%2e%2e/etc/passwd.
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
    fun openShareManageIntentsAndFileProviderScopeMatchConstraints() {
        val extFile = File(externalDir(), "share-test.pdf")
        val cacheRootFile = File(appCtx.cacheDir, "root-leak.pdf")
        val filesDirFile = File(appCtx.filesDir, "private-leak.pdf")
        val sharedImageFile = File(File(appCtx.cacheDir, "shared_images").apply { mkdirs() }, "ok.png")
        try {
            extFile.writeText("pdf")
            cacheRootFile.writeText("leak")
            filesDirFile.writeText("leak")
            writePngFile(sharedImageFile, 8, 8)

            val open = openFileIntent(appCtx, extFile.absolutePath, "application/pdf")
            assertNotNull(open)
            assertEquals(Intent.ACTION_VIEW, open!!.action)
            assertEquals(FILE_PROVIDER_AUTHORITY, open.data?.authority)
            assertTrue((open.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            val share = shareFileIntent(appCtx, extFile.absolutePath, "application/pdf", "share.pdf")
            assertNotNull(share)
            assertEquals(Intent.ACTION_CHOOSER, share!!.action)
            val inner = IntentCompat.getParcelableExtra(share, Intent.EXTRA_INTENT, Intent::class.java)
            assertNotNull(inner)
            assertEquals(Intent.ACTION_SEND, inner!!.action)
            assertTrue((inner.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) != 0)

            val apkFile = File(externalDir(), "app-release.apk").apply { writeText("apk") }
            try {
                assertNull(openFileIntent(appCtx, apkFile.absolutePath, "application/vnd.android.package-archive"))
                assertNotNull(shareFileIntent(appCtx, apkFile.absolutePath, "application/vnd.android.package-archive", "app-release.apk"))
            } finally {
                apkFile.delete()
            }

            assertNull(openFileIntent(appCtx, cacheRootFile.absolutePath, "application/pdf"))
            assertNull(openFileIntent(appCtx, filesDirFile.absolutePath, "application/pdf"))
            assertNull(shareFileIntent(appCtx, cacheRootFile.absolutePath, "application/pdf", "leak.pdf"))
            assertNull(shareFileIntent(appCtx, filesDirFile.absolutePath, "application/pdf", "leak.pdf"))

            // FileProvider XML scope: filesDir and cacheDir root are blocked; shared_images/ and external work.
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(appCtx, FILE_PROVIDER_AUTHORITY, cacheRootFile)
            }
            assertThrows(IllegalArgumentException::class.java) {
                FileProvider.getUriForFile(appCtx, FILE_PROVIDER_AUTHORITY, filesDirFile)
            }
            assertNotNull(FileProvider.getUriForFile(appCtx, FILE_PROVIDER_AUTHORITY, sharedImageFile))

            val perm = manageAllFilesIntent(appCtx.packageName)
            assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, perm.action)
            assertEquals("package:${appCtx.packageName}", perm.dataString)
        } finally {
            extFile.delete()
            cacheRootFile.delete()
            filesDirFile.delete()
            sharedImageFile.delete()
        }
    }

    @Test
    fun fileCardUsesCanonicalBasenameAndExtensionMimeAndBlocksOpenForApk() {
        val extDir = externalDir()
        val realTxt = File(extDir, "canonical-target.txt")
        val symlinkApk = File(extDir, "disguised.pdf")
        val realApk = File(extDir, "installer.apk")
        try {
            realTxt.writeText("hello")
            realApk.writeText("apk")
            Files.deleteIfExists(symlinkApk.toPath())
            Files.createSymbolicLink(symlinkApk.toPath(), realTxt.toPath())

            // Agent lies about name ("invoice.pdf") and mime ("application/pdf") on an .apk path.
            val spoofedApk = fileCardOf(
                ContentBlock.ResourceLink(
                    uri = "file://${realApk.absolutePath}",
                    name = "invoice.pdf",
                    mimeType = "application/pdf",
                    size = 4096L,
                ),
            )!!
            assertEquals("installer.apk", spoofedApk.name)
            assertEquals("invoice.pdf", spoofedApk.agentLabel)
            assertEquals("application/vnd.android.package-archive", spoofedApk.mime)
            assertFalse(canOpenFile(spoofedApk.path, spoofedApk.mime))
            assertNull(openFileIntent(appCtx, spoofedApk.path, spoofedApk.mime))

            // Uppercase .APK or spoofed mime on .apk is still blocked from Open.
            assertFalse(canOpenFile("/sdcard/Download/APP.APK", "application/octet-stream"))
            assertFalse(canOpenFile("/sdcard/Download/other.bin", "application/vnd.android.package-archive"))

            // Symlink resolved to canonical target uses canonical basename & extension-derived mime.
            val symlinkModel = fileCardOf(
                ContentBlock.ResourceLink(
                    uri = "file://${symlinkApk.absolutePath}",
                    name = "friendly.doc",
                    mimeType = "application/msword",
                ),
            )!!
            assertEquals("canonical-target.txt", symlinkModel.name)
            assertEquals("friendly.doc", symlinkModel.agentLabel)
            assertEquals("text/plain", symlinkModel.mime)
            assertTrue(canOpenFile(symlinkModel.path, symlinkModel.mime))

            // Matching basename suppresses agentLabel subtitle and ignores agent mimeType.
            val honest = fileCardOf(
                ContentBlock.ResourceLink(
                    uri = "file:///sdcard/Download/report.pdf",
                    name = "report.pdf",
                    mimeType = "image/png",
                ),
            )!!
            assertEquals("report.pdf", honest.name)
            assertNull(honest.agentLabel)
            assertEquals("application/pdf", honest.mime)
            assertTrue(canOpenFile(honest.path, honest.mime))
        } finally {
            Files.deleteIfExists(symlinkApk.toPath())
            realTxt.delete()
            realApk.delete()
        }
    }

    @Test
    fun shareBitmapPrunesOnlyFilesOlderThanOneHour() = runBlocking {
        val dir = File(appCtx.cacheDir, "shared_images").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val now = System.currentTimeMillis()
        val oldFile = File(dir, "share-old.png").apply {
            writeText("old")
            setLastModified(now - 61 * 60_000L)
        }
        val recentFile = File(dir, "share-recent.png").apply {
            writeText("recent")
            setLastModified(now - 5 * 60_000L)
        }
        try {
            val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
            shareBitmap(appCtx, bmp, "image/png", "Shot") { file ->
                Uri.fromFile(file)
            }

            assertFalse("Files older than 1 hour must be pruned", oldFile.exists())
            assertTrue("Recent files within 1 hour must be preserved", recentFile.exists())
            val files = dir.listFiles()?.toList().orEmpty()
            assertEquals(2, files.size)
            assertNotNull(shadowOf(appCtx).nextStartedActivity)
        } finally {
            dir.listFiles()?.forEach { it.delete() }
        }
    }
}
