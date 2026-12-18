package com.prajanova.agent.notes

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class NotesRepositoryTest {
    private lateinit var db: NotesDb
    private var now = 1L
    private lateinit var repo: NotesRepository

    @Before fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, NotesDb::class.java).allowMainThreadQueries().build()
        repo = NotesRepository(db.dao()) { now }
    }

    @After fun tearDown() = db.close()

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
