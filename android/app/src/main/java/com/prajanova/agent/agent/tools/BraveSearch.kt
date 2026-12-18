package com.prajanova.agent.agent.tools

import android.content.Context
import com.prajanova.agent.BuildConfig
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request

/** One web result: [title] and [snippet] are HTML-stripped; [url] is the citation the model can show. */
data class WebHit(val title: String, val url: String, val snippet: String)

sealed interface SearchResult {
    data class Hits(val results: List<WebHit>) : SearchResult
    /** No matches, a non-2xx reply, a timeout or a malformed body: the tool says "No results". */
    object None : SearchResult
    /** No token was built in: the tool says web search isn't set up. */
    object NotConfigured : SearchResult
}

/**
 * Brave Search, the only thing in [WebSearch] that touches the network. Blocking (callers run it on an IO
 * dispatcher); every failure collapses to [SearchResult.None] so a search never crashes a turn. The token
 * comes from `BuildConfig.BRAVE_TOKEN` (the git-ignored root `.env`); blank means [SearchResult.NotConfigured].
 */
class BraveSearch(
    private val token: String,
    private val client: OkHttpClient,
    private val endpoint: HttpUrl,
) {
    fun search(query: String): SearchResult {
        if (token.isBlank()) return SearchResult.NotConfigured
        val url = endpoint.newBuilder()
            .addQueryParameter("q", query)
            .addQueryParameter("count", MAX_RESULTS.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("X-Subscription-Token", token)
            .build()
        return try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return SearchResult.None
                val body = resp.body?.string().orEmpty()
                val hits = JSON.decodeFromString<BraveResponse>(body).web?.results.orEmpty()
                    .asSequence()
                    .map { WebHit(it.title.clean(), it.url.trim(), it.description.clean().take(MAX_SNIPPET)) }
                    .filter { it.url.isNotBlank() }
                    .take(MAX_RESULTS)
                    .toList()
                if (hits.isEmpty()) SearchResult.None else SearchResult.Hits(hits)
            }
        } catch (_: Exception) {
            SearchResult.None
        }
    }

    companion object {
        const val MAX_RESULTS = 4
        const val MAX_SNIPPET = 300
        private const val ENDPOINT = "https://api.search.brave.com/res/v1/web/search"
        private val JSON = Json { ignoreUnknownKeys = true }

        fun create(context: Context): BraveSearch {
            val client = OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .callTimeout(12, TimeUnit.SECONDS)
                .connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                .build()
            return BraveSearch(BuildConfig.BRAVE_TOKEN, client, ENDPOINT.toHttpUrl())
        }
    }
}

/** Removes HTML tags and unescapes the few entities Brave emits, then collapses whitespace to single spaces. */
internal fun String.clean(): String =
    replace(TAG_RE, "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&#x27;", "'")
        .replace(WHITESPACE_RE, " ")
        .trim()

private val TAG_RE = Regex("<[^>]*>")
private val WHITESPACE_RE = Regex("\\s+")

@Serializable private data class BraveResponse(val web: BraveWeb? = null)
@Serializable private data class BraveWeb(val results: List<BraveHit> = emptyList())
@Serializable private data class BraveHit(
    val title: String = "",
    val url: String = "",
    val description: String = "",
)
