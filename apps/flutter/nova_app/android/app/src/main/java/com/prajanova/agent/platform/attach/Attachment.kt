package com.prajanova.agent.platform.attach

import java.io.File

/** What the user gave NovaAgent to read. [file] is a private copy in the cache; [pages] is set for PDFs. */
data class Attachment(val name: String, val kind: Kind, val file: File, val pages: Int? = null) {
    enum class Kind { PICTURE, PDF, TEXT }

    val label: String get() = if (pages == null) name else "$name · $pages ${if (pages == 1) "page" else "pages"}"
}

sealed interface AttachResult {
    data class Ok(val attachment: Attachment) : AttachResult
    data class Failed(val message: String) : AttachResult
}

/** The chat's view of [AttachmentStore]; a seam for tests. */
interface Attachments {
    /** Copies what [uri] points at into private storage. */
    suspend fun open(uri: String): AttachResult
    fun delete(attachment: Attachment)
}

/** One page of a document; [number] is null for files without pages. */
data class DocPage(val number: Int?, val text: String)

/** A document's text. [note] tells the user what was left out, null when nothing was. */
data class DocText(val pages: List<DocPage>, val note: String? = null)

/** Reads the text of an attached file; a seam for tests. */
interface DocReader {
    /** The document's own text, or null for a PDF that has none (a scan). Throws [java.io.IOException] when unreadable. */
    suspend fun text(attachment: Attachment): DocText?

    /** Page [number] (from 1) of a scanned PDF as a picture file. */
    suspend fun picture(attachment: Attachment, number: Int): File
}
