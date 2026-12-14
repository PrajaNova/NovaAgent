package dev.draco.launcher.agent.mcp

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

/** Minimal HTTP/1.1 request parser and response writer for [DracoMcpServer]. */
internal object McpHttp {
    const val MAX_BODY_BYTES = 1024 * 1024
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_HEADER_LINES = 128

    sealed interface ReadResult {
        data class Request(val method: String, val path: String, val body: ByteArray) : ReadResult
        data object Eof : ReadResult
        data class Failure(
            val status: Int,
            val reason: String,
            val jsonBody: String,
            val extraHeaders: Map<String, String> = emptyMap(),
        ) : ReadResult
    }

    private class HeaderTooLargeException : IOException("Headers too large")
    private class MalformedHttpException(message: String) : IOException(message)

    fun readRequest(input: InputStream, expectedBearerBytes: ByteArray): ReadResult {
        val buffered = BufferedInputStream(input, 8192)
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
        if (parts.size != 3 || parts[0].isEmpty() || parts[1].isEmpty() || !parts[2].startsWith("HTTP/1.")) {
            return error(400, "Bad Request", "malformed request line")
        }
        val method = parts[0]
        val path = parts[1].substringBefore('?')

        val authHeaders = ArrayList<ByteArray>(1)
        val contentLengths = ArrayList<String>(1)
        val transferEncodings = ArrayList<String>(1)
        var lineCount = 0

        while (true) {
            val line = try {
                readLineBytes(buffered, headerBudget)
                    ?: return error(400, "Bad Request", "unexpected EOF in headers")
            } catch (_: HeaderTooLargeException) {
                return error(431, "Request Header Fields Too Large", "headers too large")
            } catch (_: MalformedHttpException) {
                return error(400, "Bad Request", "malformed header")
            }

            if (line.isEmpty()) break
            if (++lineCount > MAX_HEADER_LINES) {
                return error(431, "Request Header Fields Too Large", "too many headers")
            }

            val colon = line.indexOf(':'.code.toByte())
            if (colon <= 0) {
                return error(400, "Bad Request", "malformed header")
            }
            val name = String(line, 0, colon, Charsets.ISO_8859_1).trim().lowercase(Locale.ROOT)
            val rawValue = trimOws(line, colon + 1, line.size)

            when (name) {
                "authorization" -> authHeaders += rawValue
                "content-length" -> contentLengths += String(rawValue, Charsets.ISO_8859_1)
                "transfer-encoding" -> transferEncodings += String(rawValue, Charsets.ISO_8859_1)
            }
        }

        if (!isAuthorized(authHeaders, expectedBearerBytes)) {
            return error(
                status = 401,
                reason = "Unauthorized",
                message = "unauthorized",
                extraHeaders = mapOf("WWW-Authenticate" to "Bearer"),
            )
        }

        if (path != "/mcp") {
            return error(404, "Not Found", "not found")
        }

        if (method != "POST") {
            return error(
                status = 405,
                reason = "Method Not Allowed",
                message = "method not allowed",
                extraHeaders = mapOf("Allow" to "POST"),
            )
        }

        if (transferEncodings.isNotEmpty() && contentLengths.isNotEmpty()) {
            return error(400, "Bad Request", "conflicting framing headers")
        }

        if (transferEncodings.isNotEmpty()) {
            if (transferEncodings.size != 1 || !transferEncodings[0].equals("chunked", ignoreCase = true)) {
                return error(400, "Bad Request", "unsupported transfer-encoding")
            }
            return try {
                readChunkedBody(buffered)?.let { ReadResult.Request(method, path, it) }
                    ?: error(413, "Payload Too Large", "payload too large")
            } catch (_: HeaderTooLargeException) {
                error(431, "Request Header Fields Too Large", "chunk headers too large")
            } catch (_: MalformedHttpException) {
                error(400, "Bad Request", "malformed chunked body")
            }
        }

        val length = if (contentLengths.isEmpty()) {
            0
        } else {
            val parsed = parseContentLength(contentLengths)
                ?: return error(400, "Bad Request", "invalid Content-Length")
            if (parsed > MAX_BODY_BYTES) {
                return error(413, "Payload Too Large", "payload too large")
            }
            parsed.toInt()
        }

        val body = readExact(buffered, length)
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

    private fun parseContentLength(values: List<String>): Long? {
        var common: Long? = null
        for (raw in values) {
            val v = raw.trim().toLongOrNull() ?: return null
            if (v < 0) return null
            if (common == null) {
                common = v
            } else if (common != v) {
                return null
            }
        }
        return common
    }

    private fun readExact(input: InputStream, length: Int): ByteArray? {
        if (length == 0) return ByteArray(0)
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read == -1) return null
            offset += read
        }
        return buf
    }

    private fun readChunkedBody(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val lineBudget = intArrayOf(0)
        while (true) {
            val sizeLineBytes = readLineBytes(input, lineBudget)
                ?: throw MalformedHttpException("EOF reading chunk size")
            val sizeToken = String(sizeLineBytes, Charsets.ISO_8859_1).substringBefore(';').trim()
            val chunkSize = sizeToken.toIntOrNull(16)
                ?: throw MalformedHttpException("Invalid chunk size")
            if (chunkSize < 0) throw MalformedHttpException("Negative chunk size")
            if (chunkSize == 0) {
                while (true) {
                    val trailer = readLineBytes(input, lineBudget)
                        ?: throw MalformedHttpException("EOF reading chunk trailer")
                    if (trailer.isEmpty()) break
                }
                return out.toByteArray()
            }
            if (out.size().toLong() + chunkSize > MAX_BODY_BYTES) {
                return null
            }
            val chunk = readExact(input, chunkSize)
                ?: throw MalformedHttpException("EOF reading chunk data")
            out.write(chunk)
            val crlf = readLineBytes(input, lineBudget)
                ?: throw MalformedHttpException("EOF after chunk data")
            if (crlf.isNotEmpty()) throw MalformedHttpException("Expected CRLF after chunk")
        }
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
            if (b == '\n'.code) {
                val raw = buf.toByteArray()
                val end = if (raw.isNotEmpty() && raw[raw.size - 1] == '\r'.code.toByte()) raw.size - 1 else raw.size
                return raw.copyOf(end)
            }
            buf.write(b)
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
    ) = ReadResult.Failure(
        status = status,
        reason = reason,
        jsonBody = """{"error":"$message"}""",
        extraHeaders = extraHeaders,
    )
}
