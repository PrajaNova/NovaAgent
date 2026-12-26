package com.prajanova.agent.core

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class EmbedAssetCopyTest {
    @Test
    fun copyAssetIfChangedCopiesAndSkipsSameSize() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val assetPath = "skills/notes/SKILL.md"
        val expected = app.assets.open(assetPath).use { it.readBytes() }
        val dir = java.nio.file.Files.createTempDirectory("nova-embed-test").toFile()
        try {
            val dest = File(dir, "embed/test.bin")
            val size = expected.size.toLong()
            copyAssetIfChanged(app.assets, assetPath, dest) { size }
            assertTrue(dest.isFile)
            assertEquals(size, dest.length())
            assertTrue(dest.readBytes().contentEquals(expected))

            // Same size should be left untouched (no rewrite).
            val sentinel = ByteArray(expected.size) { 0x42 }
            dest.writeBytes(sentinel)
            copyAssetIfChanged(app.assets, assetPath, dest) { size }
            assertTrue(dest.readBytes().contentEquals(sentinel))

            // Different size triggers a fresh copy.
            dest.writeBytes(byteArrayOf(1, 2, 3))
            copyAssetIfChanged(app.assets, assetPath, dest) { size }
            assertTrue(dest.readBytes().contentEquals(expected))

            // Unknown asset size (-1L) falls back to copying.
            dest.writeBytes(sentinel)
            copyAssetIfChanged(app.assets, assetPath, dest) { -1L }
            assertTrue(dest.readBytes().contentEquals(expected))
        } finally {
            dir.deleteRecursively()
        }
    }
}
