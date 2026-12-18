package com.prajanova.agent.notes

data class Note(val id: Long, val text: String, val createdAt: Long)

class NotesRepository(private val dao: NotesDao, private val clock: () -> Long) {
    suspend fun add(text: String): Long = dao.insert(NoteEntity(text = text, createdAt = clock()))

    suspend fun list(): List<Note> = dao.all().map { Note(it.id, it.text, it.createdAt) }

    suspend fun delete(id: Long): Boolean = dao.delete(id) > 0
}
