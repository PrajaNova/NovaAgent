package com.prajanova.agent.platform.attach

import android.app.Application
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class AttachmentStoreTest {
    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val dir get() = File(app.cacheDir, "attachments")
    private var deletes = 0
    private val store by lazy { AttachmentStore(app, Dispatchers.Unconfined, onDelete = { deletes++ }) }

    private fun provide(name: String, text: String): String = Uri.parse("content://files/$name").also {
        shadowOf(app.contentResolver).registerInputStream(it, ByteArrayInputStream(text.toByteArray()))
    }.toString()

    @Test fun copiesReadsAndDeletesATextFile() = runTest {
        val a = (store.open(provide("notes.md", "buy milk")) as AttachResult.Ok).attachment
        assertEquals("notes.md", a.name)
        assertEquals(Attachment.Kind.TEXT, a.kind)
        assertEquals(DocText(listOf(DocPage(null, "buy milk"))), store.text(a))
        store.delete(a)
        assertFalse(a.file.exists())
        assertEquals(emptyList<File>(), dir.listFiles()!!.toList())
        assertEquals(1, deletes)
    }

    @Test fun aVeryLongTextIsCutAndSaysSo() = runTest {
        val a = (store.open(provide("big.txt", "x".repeat(AttachmentStore.MAX_CHARS + 5))) as AttachResult.Ok).attachment
        val doc = store.text(a)!!
        assertEquals(AttachmentStore.MAX_CHARS, doc.pages.single().text.length)
        assertEquals(AttachmentStore.CUT, doc.note)
    }

    @Test fun otherFilesAreRefusedAndLeaveNothingBehind() = runTest {
        assertEquals(AttachResult.Failed(AttachmentStore.UNSUPPORTED), store.open(provide("song.mp3", "x")))
        assertTrue(store.open("content://files/missing.txt") is AttachResult.Failed)
        assertTrue(dir.listFiles().orEmpty().isEmpty())
    }

    @Test fun startUpKeepsOnlyAFreshScanAndWhatCameAfter() {
        val start = 1_000_000_000_000L
        fun entry(name: String, at: Long) = File(dir, name).apply { mkdirs(); setLastModified(at) }
        val old = entry("old", start - 5_000)
        val scan = entry("scan-1.jpg", start - 60_000)
        val oldScan = entry("scan-0.jpg", start - 3_600_000)
        val new = entry("new", start + 1_000)
        store.clearOld(start)
        assertEquals(listOf(false, true, false, true), listOf(old, scan, oldScan, new).map { it.exists() })
    }

    @Test fun kinds() {
        assertEquals(Attachment.Kind.PICTURE, AttachmentStore.kindOf("a", "image/heic"))
        assertEquals(Attachment.Kind.PDF, AttachmentStore.kindOf("a.PDF", "application/octet-stream"))
        assertEquals(Attachment.Kind.TEXT, AttachmentStore.kindOf("a.md", "application/octet-stream"))
        assertEquals(null, AttachmentStore.kindOf("a.docx", "application/zip"))
    }

    @Test fun copyingStopsOverTheLimit() {
        assertTrue(AttachmentStore.copyUpTo(3, ByteArrayInputStream(ByteArray(3)), ByteArrayOutputStream()))
        assertFalse(AttachmentStore.copyUpTo(3, ByteArrayInputStream(ByteArray(4)), ByteArrayOutputStream()))
    }
}
