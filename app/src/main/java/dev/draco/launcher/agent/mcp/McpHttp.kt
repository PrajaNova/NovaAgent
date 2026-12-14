package dev.draco.launcher.agent.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/** Minimal strict HTTP/1.x request parser and response writer for [DracoMcpServer]. */
internal object McpHttp {
    const val MAX_BODY_BYTES = 1024 * 1024
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_HEADER_LINES = 64
    private const val READ_CHUNK_BYTES = 8 * 1024

    sealed interface ReadResult {
        data class Request(val method: String, val path: String, val body: ByteArray) : ReadResult
        data object Eof : ReadResult
        data class Failure(
            val status: Int,
            val reason: String,
            val jsonBody: String,
            val extraHeaders: Map<String, String> = emptyMap(),
            val omitBody: Boolean = false,
        ) : ReadResult
    }

    private class HeaderTooLargeException : IOException("Headers too large")
    private class MalformedHttpException(message: String) : IOException(message)

    fun readRequest(input: InputStream, expectedBearerBytes: ByteArray): ReadResult {
        val buffered = BufferedInputStream(input, READ_CHUNK_BYTES)
        val headerBudget = intArrayOf(0)

        val requestLineBytes = try {
            readLineBytes(buffered, headerBudget) ?: return ReadResult.Eof
        } catch (_: HeaderTooLargeException) {
            return error(431, "Request Header Fields Too Large", "headers too large")
        } catch (_: MalformedHttpException) {
            return error(400, "Bad Request", "malformed request line")
        }

        val requestLine = String(requestLineBytes, Charsets.ISO_8859_1)
        val parts = requestLine.split(' ')
        if (parts.size != 3 ||
            !isTokenString(parts[0]) ||
            !isRequestTarget(parts[1]) ||
            (parts[2] != "HTTP/1.1" && parts[2] != "HTTP/1.0")
        ) {
            return error(400, "Bad Request", "malformed request line")
        }
        val method = parts[0]
        val path = parts[1].substringBefore('?')
        val version = parts[2]
        val isHead = method == "HEAD"

        val authHeaders = ArrayList<ByteArray>(1)
        val contentLengths = ArrayList<String>(1)
        var hasTransferEncoding = false
        var hostCount = 0
        var lineCount = 0

        while (true) {
            val line = try {
                readLineBytes(buffered, headerBudget)
                    ?: return error(400, "Bad Request", "unexpected EOF in headers", omitBody = isHead)
            } catch (_: HeaderTooLargeException) {
                return error(431, "Request Header Fields Too Large", "headers too large", omitBody = isHead)
            } catch (_: MalformedHttpException) {
                return error(400, "Bad Request", "malformed header", omitBody = isHead)
            }

            if (line.isEmpty()) break
            if (++lineCount > MAX_HEADER_LINES) {
                return error(431, "Request Header Fields Too Large", "too many headers", omitBody = isHead)
            }

            val colon = line.indexOf(':'.code.toByte())
            if (colon <= 0) {
                return error(400, "Bad Request", "malformed header", omitBody = isHead)
            }
            for (i in 0 until colon) {
                if (!isTokenByte(line[i])) {
                    return error(400, "Bad Request", "malformed header name", omitBody = isHead)
                }
            }
            val rawValue = trimOws(line, colon + 1, line.size)
            if (hasForbiddenCtl(rawValue)) {
                return error(400, "Bad Request", "malformed header value", omitBody = isHead)
            }
            val name = String(line, 0, colon, Charsets.US_ASCII).lowercase(Locale.ROOT)

            when (name) {
                "authorization" -> authHeaders += rawValue
                "content-length" -> contentLengths += String(rawValue, Charsets.ISO_8859_1)
                "transfer-encoding" -> hasTransferEncoding = true
                "host" -> hostCount++
            }
        }

        if ((version == "HTTP/1.1" && hostCount != 1) || hostCount > 1) {
            return error(400, "Bad Request", "invalid Host header", omitBody = isHead)
        }
        if (authHeaders.size > 1) {
            return error(400, "Bad Request", "duplicate Authorization", omitBody = isHead)
        }
        if (contentLengths.size > 1) {
            return error(400, "Bad Request", "duplicate Content-Length", omitBody = isHead)
        }
        if (hasTransferEncoding && contentLengths.isNotEmpty()) {
            return error(400, "Bad Request", "conflicting framing headers", omitBody = isHead)
        }
        if (contentLengths.isNotEmpty() && !isDigitsOnly(contentLengths[0])) {
            return error(400, "Bad Request", "invalid Content-Length", omitBody = isHead)
        }
        if (hasTransferEncoding) {
            return error(501, "Not Implemented", "transfer-encoding not supported", omitBody = isHead)
        }

        if (!isAuthorized(authHeaders, expectedBearerBytes)) {
            return error(
                status = 401,
                reason = "Unauthorized",
                message = "unauthorized",
                extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
                omitBody = isHead,
            )
        }

        if (path != "/mcp") {
            return error(404, "Not Found", "not found", omitBody = isHead)
        }

        if (method != "POST") {
            return error(
                status = 405,
                reason = "Method Not Allowed",
                message = "method not allowed",
                extraHeaders = mapOf("Allow" to "POST"),
                omitBody = isHead,
            )
        }

        if (contentLengths.isEmpty()) {
            return error(411, "Length Required", "Content-Length required")
        }

        val parsedLength = contentLengths[0].toLongOrNull()
        if (parsedLength == null || parsedLength > MAX_BODY_BYTES) {
            return error(413, "Payload Too Large", "payload too large")
        }

        val body = readExactCapped(buffered, parsedLength.toInt())
            ?: return error(400, "Bad Request", "incomplete body")
        return ReadResult.Request(method, path, body)
    }

    fun writeJson(
        out: OutputStream,
        status: Int,
        reason: String,
        jsonBody: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        writeResponse(out, status, reason, jsonBody.toByteArray(Charsets.UTF_8), extraHeaders)
    }

    fun writeEmpty(
        out: OutputStream,
        status: Int,
        reason: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        writeResponse(out, status, reason, body = null, extraHeaders = extraHeaders)
    }

    private fun writeResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        body: ByteArray?,
        extraHeaders: Map<String, String>,
    ) {
        val headers = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            if (body != null) {
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
            } else {
                append("Content-Length: 0\r\n")
            }
            for ((k, v) in extraHeaders) {
                append(k).append(": ").append(v).append("\r\n")
            }
            append("Connection: close\r\n\r\n")
        }
        out.write(headers.toByteArray(Charsets.US_ASCII))
        if (body != null && body.isNotEmpty()) {
            out.write(body)
        }
        out.flush()
    }

    private fun isAuthorized(authHeaders: List<ByteArray>, expectedBearerBytes: ByteArray): Boolean {
        if (authHeaders.size != 1) return false
        return MessageDigest.isEqual(authHeaders[0], expectedBearerBytes)
    }

    private fun isDigitsOnly(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' }

    private fun isTokenString(value: String): Boolean =
        value.isNotEmpty() && value.all { it.code <= 0x7F && isTokenByte(it.code.toByte()) }

    private fun isRequestTarget(value: String): Boolean =
        value.isNotEmpty() && value.all { it.code in 0x21..0x7E }

    private fun isTokenByte(b: Byte): Boolean {
        val c = b.toInt() and 0xFF
        return (c in '0'.code..'9'.code) ||
            (c in 'A'.code..'Z'.code) ||
            (c in 'a'.code..'z'.code) ||
            c == '!'.code || c == '#'.code || c == '$'.code || c == '%'.code ||
            c == '&'.code || c == '\''.code || c == '*'.code || c == '+'.code ||
            c == '-'.code || c == '.'.code || c == '^'.code || c == '_'.code ||
            c == '`'.code || c == '|'.code || c == '~'.code
    }

    private fun hasForbiddenCtl(bytes: ByteArray): Boolean {
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            if ((c < 0x20 && c != 0x09) || c == 0x7F) return true
        }
        return false
    }

    private fun readExactCapped(input: InputStream, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val out = ByteArrayOutputStream(minOf(length, READ_CHUNK_BYTES))
        val chunk = ByteArray(READ_CHUNK_BYTES)
        var remaining = length
        while (remaining > 0) {
            val read = input.read(chunk, 0, minOf(chunk.size, remaining))
            if (read == -1) return null
            out.write(chunk, 0, read)
            remaining -= read
        }
        return out.toByteArray()
    }

    private fun readLineBytes(input: InputStream, budget: IntArray): ByteArray? {
        val buf = ByteArrayOutputStream(128)
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (buf.size() == 0) null else throw MalformedHttpException("Truncated line")
            }
            budget[0] += 1
            if (budget[0] > MAX_HEADER_BYTES) {
                throw HeaderTooLargeException()
            }
            when (b) {
                '\r'.code -> {
                    val next = input.read()
                    if (next == -1) throw MalformedHttpException("Truncated line")
                    budget[0] += 1
                    if (budget[0] > MAX_HEADER_BYTES) {
                        throw HeaderTooLargeException()
                    }
                    if (next != '\n'.code) throw MalformedHttpException("CR without LF")
                    return buf.toByteArray()
                }
                '\n'.code -> throw MalformedHttpException("Bare LF")
                0 -> throw MalformedHttpException("NUL byte")
                else -> buf.write(b)
            }
        }
    }

    private fun trimOws(bytes: ByteArray, start: Int, end: Int): ByteArray {
        var s = start
        var e = end
        while (s < e && isOws(bytes[s])) s++
        while (e > s && isOws(bytes[e - 1])) e--
        return bytes.copyOfRange(s, e)
    }

    private fun isOws(b: Byte): Boolean = b == ' '.code.toByte() || b == '\t'.code.toByte()

    private fun ByteArray.indexOf(target: Byte): Int {
        for (i in indices) {
            if (this[i] == target) return i
        }
        return -1
    }

    private fun error(
        status: Int,
        reason: String,
        message: String,
        extraHeaders: Map<String, String> = emptyMap(),
        omitBody: Boolean = false,
    ) = ReadResult.Failure(
        status = status,
        reason = reason,
        jsonBody = """{"error":"$message"}""",
        extraHeaders = extraHeaders,
        omitBody = omitBody,
    )
}
