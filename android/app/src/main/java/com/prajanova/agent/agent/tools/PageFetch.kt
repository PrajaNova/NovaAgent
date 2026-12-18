package com.prajanova.agent.agent.tools

import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request

/** Up to this many characters of page text go back to the model (matches read_file). */
const val PAGE_LIMIT = 8000

sealed interface FetchResult {
    data class Text(val content: String, val truncated: Boolean) : FetchResult
    /** The URL or the response is not a fetchable web page (bad scheme/host, non-HTML body). */
    data class Blocked(val reason: String) : FetchResult
    /** A network error or a non-2xx response. */
    object Failed : FetchResult
}

/**
 * Fetches a web page's readable text. The only thing in [FetchPage] that touches the network. Blocking
 * (callers run it on an IO dispatcher). The tool checks [urlBlockReason] before calling this; the real
 * client also re-blocks internal hosts on redirect hops.
 */
class PageFetcher(private val client: OkHttpClient) {
    fun fetch(url: String): FetchResult {
        val request = Request.Builder().url(url).header("Accept", "text/html,application/xhtml+xml").build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return FetchResult.Failed
                val type = resp.header("Content-Type").orEmpty()
                if (!type.isWebPage()) return FetchResult.Blocked("that link isn't a web page")
                val raw = resp.body?.source()?.let { src ->
                    src.request(MAX_PAGE_BYTES + 1L)
                    src.buffer.snapshot().utf8()
                }.orEmpty()
                val text = htmlToText(raw)
                val truncated = text.length > PAGE_LIMIT || raw.toByteArray().size > MAX_PAGE_BYTES
                FetchResult.Text(text.take(PAGE_LIMIT), truncated)
            }
        } catch (_: IOException) {
            FetchResult.Failed
        } catch (_: Exception) {
            FetchResult.Failed
        }
    }

    companion object {
        private const val MAX_PAGE_BYTES = 2_000_000L

        fun create(): PageFetcher {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .addNetworkInterceptor(BlockInternalHosts)
                .build()
            return PageFetcher(client)
        }
    }
}

/** Blocks internal hosts on every hop (including redirects), so a redirect can't reach a private address. */
private object BlockInternalHosts : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val host = chain.request().url.host
        if (isBlockedHost(host)) throw IOException("blocked host")
        return chain.proceed(chain.request())
    }
}

/** Upgrades `http://` to `https://` because cleartext is disabled on Android. */
fun upgradeToHttps(url: String): String {
    val u = url.trim().toHttpUrlOrNull() ?: return url.trim()
    return if (u.scheme == "http") u.newBuilder().scheme("https").build().toString() else u.toString()
}

/** Null when [url] is a fetchable public http(s) URL; otherwise the reason it is refused. */
fun urlBlockReason(url: String): String? {
    val u = url.trim().toHttpUrlOrNull() ?: return "that isn't a valid web address"
    if (u.scheme != "http" && u.scheme != "https") return "only http and https links can be fetched"
    if (isBlockedHost(u.host)) return "that address is local or private, so I won't fetch it"
    return null
}

/** True for localhost, private/link-local/loopback IP ranges, bare names and .local/.internal hosts. */
internal fun isBlockedHost(host: String): Boolean {
    val h = host.trim().lowercase().removePrefix("[").removeSuffix("]")
    if (h.isEmpty()) return true
    if (h == "localhost" || h.endsWith(".localhost")) return true
    if (h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".lan")) return true
    // IPv6 loopback / unique-local / link-local.
    if (h == "::1" || h.startsWith("fc") || h.startsWith("fd") || h.startsWith("fe80")) return true
    val octets = h.split(".")
    if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
        val (a, b) = octets[0].toInt() to octets[1].toInt()
        return when {
            a == 127 || a == 10 || a == 0 -> true
            a == 169 && b == 254 -> true // link-local, incl. cloud metadata 169.254.169.254
            a == 172 && b in 16..31 -> true
            a == 192 && b == 168 -> true
            else -> false
        }
    }
    // A host with no dot (e.g. "intranet") is not a public domain.
    return !h.contains('.')
}

private fun String.isWebPage(): Boolean {
    val t = substringBefore(';').trim().lowercase()
    return t.startsWith("text/") || t == "application/xhtml+xml" || t == "application/xml"
}

private val SCRIPT_STYLE_RE = Regex("(?is)<(script|style|noscript)[^>]*>.*?</\\1>")
private val HTML_TAG_RE = Regex("(?s)<[^>]*>")
private val WS_RE = Regex("\\s+")

/** Strips script/style blocks and tags, unescapes common entities, and collapses whitespace. */
fun htmlToText(html: String): String =
    html.replace(SCRIPT_STYLE_RE, " ")
        .replace(HTML_TAG_RE, " ")
        .replace("&nbsp;", " ")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace(WS_RE, " ")
        .trim()
