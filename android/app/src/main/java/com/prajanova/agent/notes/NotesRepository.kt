package com.prajanova.agent.notes

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.NotesStore

data class Note(val id: Long, val text: String, val createdAt: Long)

class NotesRepository(private val store: NotesStore, private val clock: () -> Long) {
    suspend fun add(text: String): Long = withContext(Dispatchers.IO) {
        store.insert(text, clock())
    }

    suspend fun list(): List<Note> = withContext(Dispatchers.IO) {
        store.all().map { Note(it.id, it.text, it.createdAt) }
    }

    suspend fun delete(id: Long): Boolean = withContext(Dispatchers.IO) {
        store.delete(id) > 0uL
    }
}
