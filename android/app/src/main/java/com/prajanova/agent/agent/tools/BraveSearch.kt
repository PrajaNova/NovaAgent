package com.prajanova.agent.agent.tools

import android.content.Context
import com.prajanova.agent.BuildConfig
import uniffi.nova_ffi.FfiSearchResult
import uniffi.nova_ffi.NetClient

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
 * Brave Search, backed by Rust `nova-net`. Blocking (callers run it on an IO dispatcher); every failure
 * collapses to [SearchResult.None] so a search never crashes a turn. The token stays in Kotlin and is
 * passed per call; Rust never writes it to disk or logs it.
 */
class BraveSearch(
    private val token: String = BuildConfig.BRAVE_TOKEN,
    endpoint: String? = null,
) {
    private val client = NetClient(endpoint)

    fun search(query: String): SearchResult = when (val res = client.braveSearch(token, query)) {
        is FfiSearchResult.Hits -> SearchResult.Hits(res.results.map { WebHit(it.title, it.url, it.snippet) })
        FfiSearchResult.None -> SearchResult.None
        FfiSearchResult.NotConfigured -> SearchResult.NotConfigured
    }

    companion object {
        const val MAX_RESULTS = 4
        const val MAX_SNIPPET = 300

        fun create(@Suppress("UNUSED_PARAMETER") context: Context): BraveSearch =
            BraveSearch(BuildConfig.BRAVE_TOKEN)
    }
}
