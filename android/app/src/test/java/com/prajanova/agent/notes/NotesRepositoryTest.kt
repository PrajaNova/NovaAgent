package com.prajanova.agent.notes

import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.nova_ffi.NotesStore

class NotesRepositoryTest {
    private lateinit var store: NotesStore
    private var now = 1L
    private lateinit var repo: NotesRepository

    @Before fun setUp() {
        store = NotesStore.openInMemory()
        repo = NotesRepository(store) { now }
    }

    @After fun tearDown() = store.close()

    @Test fun addListDelete() = runTest {
        val id = repo.add("milk")
        assertEquals("milk", repo.list().first().text)
        assertTrue(repo.delete(id))
        assertFalse(repo.delete(id))
    }

    @Test fun listNewestFirst() = runTest {
        now = 1; val a = repo.add("a")
        now = 2; val b = repo.add("b")
        assertEquals(listOf(b, a), repo.list().map { it.id })
    }
}
