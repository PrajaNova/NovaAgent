package com.prajanova.agent.agent.tools

import uniffi.nova_ffi.FfiFetchResult
import uniffi.nova_ffi.NetClient
import uniffi.nova_ffi.netHtmlToText
import uniffi.nova_ffi.netUpgradeToHttps
import uniffi.nova_ffi.netUrlBlockReason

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
 * Fetches a web page's readable text via Rust `nova-net`. Blocking (callers run it on an IO dispatcher).
 * The Rust client enforces the local/private-address guard across redirects and DNS results.
 */
class PageFetcher(private val client: NetClient = NetClient(null)) {
    fun fetch(url: String): FetchResult = when (val res = client.fetchPage(url)) {
        is FfiFetchResult.Text -> FetchResult.Text(res.content, res.truncated)
        is FfiFetchResult.Blocked -> FetchResult.Blocked(res.reason)
        FfiFetchResult.Failed -> FetchResult.Failed
    }

    companion object {
        fun create(): PageFetcher = PageFetcher()
    }
}

/** Upgrades `http://` to `https://` because cleartext is disabled on Android. */
fun upgradeToHttps(url: String): String = netUpgradeToHttps(url)

/** Null when [url] is a fetchable public http(s) URL; otherwise the reason it is refused. */
fun urlBlockReason(url: String): String? = netUrlBlockReason(url)

/** Strips script/style blocks and tags, unescapes common entities, and collapses whitespace. */
fun htmlToText(html: String): String = netHtmlToText(html)
