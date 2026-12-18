package com.prajanova.agent.voice.models

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** The server's full size for the file, when it said (Content-Length or Content-Range total). */
internal data class FetchResult(val total: Long?)

internal class DownloadException(message: String, val retryable: Boolean) : IOException(message)

/** Where [ResumableFetch] keeps the server's ETag / Last-Modified for a `.part`, sent as `If-Range` on resume. */
internal fun validatorFile(part: File) = File(part.path + ".etag")

/** Deletes a `.part` and its validator. */
internal fun deletePart(part: File) {
    part.delete()
    validatorFile(part).delete()
}

/**
 * Downloads a URL into a `.part` file, resuming from the bytes already there with `Range` and `If-Range`
 * (so a changed file comes back whole with 200 instead of being joined onto the old bytes). Cancelling the
 * coroutine cancels the HTTP call and keeps the partial file.
 */
internal class ResumableFetch(private val http: OkHttpClient, private val io: CoroutineDispatcher) {

    /**
     * Throws [DownloadException] on HTTP errors, a bad `Content-Range`, or a body shorter or longer than
     * announced; other [IOException]s (dropped connection) leave the partial file for the next call.
     */
    suspend fun fetch(
        url: String,
        part: File,
        headers: Map<String, String>,
        onProgress: (bytes: Long, total: Long?) -> Unit,
    ): FetchResult = withContext(io) {
        part.parentFile?.mkdirs()
        var resumeFrom = if (part.isFile) part.length() else 0L
        val validator = validatorFile(part)
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder().url(url).apply {
                headers.forEach { (k, v) -> header(k, v) }
                if (resumeFrom > 0L) {
                    header("Range", "bytes=$resumeFrom-")
                    // ponytail: a .part without a validator (server sent neither) still resumes blind.
                    validator.takeIf { it.isFile }?.readText()?.let { header("If-Range", it) }
                }
            }.build()
            val call = http.newCall(req)
            var responseCompleted = false
            val result: FetchResult? = try {
                coroutineScope {
                    val cancelGuard = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!responseCompleted) call.cancel()
                        }
                    }
                    try {
                        call.execute().use { resp ->
                            if (resp.code == 416 && resumeFrom > 0L && attempt == 0) {
                                deletePart(part)
                                resumeFrom = 0L
                                responseCompleted = true
                                return@coroutineScope null
                            }
                            if (!resp.isSuccessful) {
                                throw DownloadException(
                                    "HTTP ${resp.code}",
                                    retryable = resp.code >= 500 || resp.code == 429,
                                )
                            }
                            val isPartial = resp.code == 206
                            val range = if (isPartial) parseContentRange(resp.header("Content-Range")) else null
                            if (isPartial && (range == null || range.start != resumeFrom)) {
                                deletePart(part)
                                if (attempt == 0 && resumeFrom > 0L) {
                                    resumeFrom = 0L
                                    responseCompleted = true
                                    return@coroutineScope null
                                }
                                throw DownloadException(
                                    "Invalid Content-Range: ${resp.header("Content-Range")}",
                                    retryable = true,
                                )
                            }
                            val append = isPartial && resumeFrom > 0L
                            val body = resp.body ?: throw DownloadException("Empty response body", retryable = true)
                            val contentLength = body.contentLength()
                            val total = when {
                                isPartial && range != null -> range.total
                                    ?: if (contentLength > 0L) resumeFrom + contentLength else null
                                contentLength > 0L -> contentLength
                                else -> null
                            }
                            if (!append) {
                                // If-Range takes a strong ETag or a date; a weak ETag can't be used.
                                val etag = resp.header("ETag")?.takeUnless { it.startsWith("W/") }
                                val v = etag ?: resp.header("Last-Modified")
                                if (v != null) validator.writeText(v) else validator.delete()
                            }
                            var written = if (append) resumeFrom else 0L
                            onProgress(written, total)
                            body.byteStream().use { input ->
                                FileOutputStream(part, append).use { output ->
                                    val buf = ByteArray(BUFFER_SIZE)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = input.read(buf)
                                        if (n == -1) break
                                        output.write(buf, 0, n)
                                        written += n
                                        onProgress(written, total)
                                    }
                                }
                            }
                            responseCompleted = true
                            if (total != null && written != total) {
                                throw DownloadException("Download incomplete", retryable = true)
                            }
                            FetchResult(total)
                        }
                    } finally {
                        cancelGuard.cancel()
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw e
            }
            if (result != null) return@withContext result
        }
        throw DownloadException("HTTP 416", retryable = true)
    }

    /** The file's size from a HEAD request (redirects followed), or null if the server doesn't say or fails. */
    suspend fun size(url: String, headers: Map<String, String>): Long? = withContext(io) {
        val req = Request.Builder().url(url).head().apply { headers.forEach { (k, v) -> header(k, v) } }.build()
        try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                // The final response's length, else the size Hugging Face puts on its redirect (never a
                // redirect's own Content-Length, which is the size of its tiny body).
                resp.header("Content-Length")?.toLongOrNull()?.takeIf { it > 0 }
                    ?: generateSequence(resp) { it.priorResponse }
                        .firstNotNullOfOrNull { it.header("X-Linked-Size")?.toLongOrNull()?.takeIf { n -> n > 0 } }
            }
        } catch (e: IOException) {
            null
        }
    }

    suspend fun sha256(file: File): String = withContext(io) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n == -1) break
                digest.update(buf, 0, n)
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class ContentRange(val start: Long, val end: Long, val total: Long?)

    private fun parseContentRange(header: String?): ContentRange? {
        val match = CONTENT_RANGE_REGEX.matchEntire(header ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalStr = match.groupValues[3]
        val total = if (totalStr == "*") null else totalStr.toLongOrNull() ?: return null
        if (start > end) return null
        if (total != null && end >= total) return null
        return ContentRange(start, end, total)
    }

    private companion object {
        const val BUFFER_SIZE = 64 * 1024
        val CONTENT_RANGE_REGEX = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)
    }
}
