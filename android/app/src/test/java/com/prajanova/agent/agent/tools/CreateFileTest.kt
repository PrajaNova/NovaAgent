package com.prajanova.agent.agent.tools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CreateFileTest {
    @Test fun appendsTheKindExtension() {
        assertEquals("packing list.txt", sanitizeFileName("packing list", FileKind.TXT))
        assertEquals("notes.md", sanitizeFileName("notes", FileKind.MD))
        assertEquals("trip.pdf", sanitizeFileName("trip", FileKind.PDF))
    }

    @Test fun doesNotDoubleAnExistingMatchingExtension() {
        assertEquals("trip.pdf", sanitizeFileName("trip.pdf", FileKind.PDF))
        assertEquals("trip.pdf", sanitizeFileName("trip.PDF", FileKind.PDF))
    }

    @Test fun stripsPathSeparatorsAndTraversal() {
        assertEquals("passwd.txt", sanitizeFileName("../../etc/passwd", FileKind.TXT))
        assertEquals("list.txt", sanitizeFileName("a/b\\list", FileKind.TXT))
    }

    @Test fun dropsUnsafeCharactersAndFallsBackToFile() {
        assertEquals("mylist.txt", sanitizeFileName("my:*?list", FileKind.TXT))
        assertEquals("file.txt", sanitizeFileName("", FileKind.TXT))
        assertEquals("file.txt", sanitizeFileName("///", FileKind.TXT))
    }

    @Test fun uniqueNameAddsASuffixWhenNamesExist() {
        val taken = setOf("trip.pdf", "trip-2.pdf")
        assertEquals("trip-3.pdf", uniqueFileName("trip.pdf") { it in taken })
        assertEquals("fresh.txt", uniqueFileName("fresh.txt") { it in taken })
    }

    @Test fun contentOverTheCapIsRejected() {
        assertTrue(contentTooLong("x".repeat(MAX_FILE_CONTENT + 1)))
        assertFalse(contentTooLong("x".repeat(MAX_FILE_CONTENT)))
    }

    @Test fun paginateWrapsLongLinesAcrossPages() {
        val line = "word ".repeat(100).trim() // 100 words, one logical line
        val pages = paginatePdf(line, charsPerLine = 40, linesPerPage = 5)
        assertTrue("pages=${pages.size}", pages.size >= 2)
        assertTrue(pages.all { it.size <= 5 })
        assertTrue(pages.flatten().all { it.length <= 40 })
        // No word was cut in half.
        assertFalse(pages.flatten().any { it.endsWith("wor") })
    }

    @Test fun paginateKeepsExplicitLineBreaks() {
        val pages = paginatePdf("a\nb\nc", charsPerLine = 40, linesPerPage = 10)
        assertEquals(listOf("a", "b", "c"), pages.flatten())
    }
}
