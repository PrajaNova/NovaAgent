package com.prajanova.agent.platform.attach

import java.io.File
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DocSearchTest {
    private val embedded = mutableListOf<String>()
    private var open = 0

    private fun search(file: File?) = DocSearch({ file }, UnconfinedTestDispatcher(), { _ ->
        open++
        object : Embedder {
            override fun embed(text: String): FloatArray {
                embedded += text
                return if ("price" in text || "cost" in text) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            }
            override fun close() { open-- }
        }
    })

    @Test fun ranksByMeaningIndexesOnceAndClosesTheModel() = runTest {
        val s = search(File("m"))
        val pieces = listOf("parking", "the price is 5")
        assertEquals(listOf(1, 0), s.rank("what does it cost", pieces))
        assertEquals("title: none | text: parking", embedded[0])
        assertEquals("task: search result | query: what does it cost", embedded[2])
        s.rank("cost again", pieces)
        assertEquals("only the question is new", 4, embedded.size)
        s.forget()
        s.rank("cost again", pieces)
        assertEquals(7, embedded.size)
        assertEquals(0, open)
    }

    @Test fun nullWithoutTheModel() = runTest { assertNull(search(null).rank("q", listOf("a"))) }
}
