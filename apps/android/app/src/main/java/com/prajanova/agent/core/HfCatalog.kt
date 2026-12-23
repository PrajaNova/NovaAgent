package com.prajanova.agent.core

import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import uniffi.nova_ffi.FfiHfCatalogEntry
import uniffi.nova_ffi.FfiHfSearchQuery
import uniffi.nova_ffi.FfiHfSort
import uniffi.nova_ffi.NetClient

@Serializable
data class HfCatalogEntry(
    val id: String,
    val name: String,
    val sha: String,
    val fileName: String,
    val downloadUrl: String,
    val downloads: Long,
    val likes: Long,
    val lastModified: String,
    val tags: List<String>,
    val vision: Boolean,
    val audioInput: Boolean,
    val reasoning: Boolean,
    val tools: Boolean,
    val longContext: Boolean,
    val moe: Boolean,
    val quantization: String? = null,
    val contextWindow: Int? = null,
    val languages: List<String> = emptyList(),
    val needsSignIn: Boolean = false,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    /** Architecture checked on the phone (Qwen3, Qwen3.5). */
    val tested: Boolean = false,
    /** Every GGUF file of the repo; [fileName] is one of them. */
    val files: List<String> = emptyList(),
) {
    fun toLlmModel(): LlmModel = LlmModel(
        id = id,
        name = name,
        url = downloadUrl,
        sha256 = sha256,
        sizeBytes = sizeBytes,
        minTotalRamGb = minTotalRamGbForSize(sizeBytes),
        maxContextTokens = contextWindow,
        // Image input is paused until an mmproj adapter exists.
        vision = false,
        tools = tools,
    )
}

/** Suggested minimum device RAM (marketed GB) derived from GGUF file size. */
internal fun minTotalRamGbForSize(sizeBytes: Long?): Int? {
    val bytes = sizeBytes ?: return null
    val gb = bytes / 1_000_000_000.0
    return when {
        gb < 1.5 -> 4
        gb < 3.0 -> 6
        gb < 4.5 -> 8
        gb < 7.0 -> 12
        else -> null
    }
}

enum class HfSort(val label: String) {
    Trending("Trending"),
    Downloads("Most downloads"),
    Likes("Most likes"),
    Updated("Recently updated"),
}

/** One tag of the Hub's own filter list. */
@Serializable
data class HfTag(val id: String, val label: String)

/** One group of the Hub's filter list: `pipeline_tag` (tasks), `library`, `license`, `language`, … */
@Serializable
data class HfTagGroup(val kind: String, val tags: List<HfTag>)

/** A Hugging Face search, sent to the Rust `source-hf` search. */
@Serializable
data class HfQuery(
    val text: String = "",
    val sort: HfSort = HfSort.Trending,
    val author: String? = null,
    /** A `pipeline_tag` id from the Hub's filter list. */
    val pipelineTag: String? = null,
    /** Tag ids from the Hub's filter list; a model must have all of them. */
    val tags: List<String> = emptyList(),
) {
    val isDefault: Boolean get() = normalized() == HfQuery()

    /** Trimmed text and author and no repeated tags, so "qwen " and "qwen" are one search. */
    fun normalized(): HfQuery = copy(
        text = text.trim(),
        author = author?.trim()?.takeIf { it.isNotEmpty() },
        pipelineTag = pipelineTag?.takeIf { it.isNotBlank() },
        tags = tags.filter { it.isNotBlank() }.distinct(),
    )
}

@Serializable
private data class HfTagsCache(val fetchedAtMs: Long, val groups: List<HfTagGroup>)

@Serializable
private data class HfCatalogCache(
    val fetchedAtMs: Long,
    val entries: List<HfCatalogEntry>,
    val nextCursor: String? = null,
)

data class HfCatalogState(
    val entries: List<HfCatalogEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val query: HfQuery = HfQuery(),
    val nextCursor: String? = null,
    val loadingMore: Boolean = false,
)

/**
 * Searches the Hugging Face `.gguf` catalog via Rust `source-hf` (one page at a time) and caches the default
 * search's first page for 24 h. A new [search] cancels the one before and drops its results.
 */
class HfCatalogRepository(
    private val cacheFile: File,
    private val scope: CoroutineScope,
    private val net: NetClient = NetClient(null),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    /** The owner's Hugging Face token, if any. Blocking. */
    private val token: () -> String? = { null },
) {
    private val _state = MutableStateFlow(HfCatalogState())
    val state: StateFlow<HfCatalogState> = _state.asStateFlow()

    private val _tagGroups = MutableStateFlow<List<HfTagGroup>>(emptyList())

    /** The Hub's filter list for the filter drawer; empty until [ensureTags] has loaded it. */
    val tagGroups: StateFlow<List<HfTagGroup>> = _tagGroups.asStateFlow()
    private var tagsJob: Job? = null
    private val tagsFile = File(cacheFile.parentFile, "${cacheFile.nameWithoutExtension}_tags.json")

    /** File choices and looked-up sizes by repo, kept across searches. */
    private val remembered = java.util.concurrent.ConcurrentHashMap<String, HfCatalogEntry>()

    private val cacheLock = Mutex()
    private var started = false
    private var searchJob: Job? = null
    private var moreJob: Job? = null
    @Volatile
    private var cacheTimestampMs: Long = 0L

    /** Loads the Hub's filter list (cached 24 h); a failed load is tried again on the next call. */
    fun ensureTags() {
        if (_tagGroups.value.isNotEmpty() || tagsJob?.isActive == true) return
        tagsJob = scope.launch {
            val cached = withContext(io) {
                runCatching { json.decodeFromString<HfTagsCache>(tagsFile.readText()) }.getOrNull()
            }
            if (cached != null) _tagGroups.value = cached.groups
            if (cached != null && clock() - cached.fetchedAtMs < CACHE_TTL_MS) return@launch
            val fetched = try {
                withContext(io) {
                    net.hfTagGroups(token()).map { g -> HfTagGroup(g.kind, g.tags.map { HfTag(it.id, it.label) }) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (!fetched.isNullOrEmpty()) {
                _tagGroups.value = fetched
                withContext(io) {
                    runCatching {
                        tagsFile.parentFile?.mkdirs()
                        tagsFile.writeText(json.encodeToString(HfTagsCache(clock(), fetched)))
                    }
                }
            }
        }
    }

    fun ensureLoaded() {
        if (started) return
        started = true
        scope.launch {
            val cached = withContext(io) { readCache() }
            if (cached != null && _state.value.query.isDefault) {
                cacheTimestampMs = cached.fetchedAtMs
                _state.update { it.copy(entries = cached.entries, nextCursor = cached.nextCursor, error = null) }
                if (clock() - cached.fetchedAtMs < CACHE_TTL_MS) return@launch
            }
            refresh()
        }
    }

    /** Fetches the current search's first page again (Retry). */
    fun refresh() {
        if (searchJob?.isActive == true) return
        startSearch(_state.value.query, debounce = false)
    }

    /** Searches for [query] 400 ms after the last call; the list empties at once, so no old card is tapped. */
    fun search(query: HfQuery) {
        val q = query.normalized()
        if (q == _state.value.query) return
        _state.update {
            it.copy(query = q, entries = emptyList(), nextCursor = null, loading = true, loadingMore = false, error = null)
        }
        startSearch(q, debounce = true)
    }

    private fun startSearch(q: HfQuery, debounce: Boolean) {
        searchJob?.cancel()
        moreJob?.cancel()
        searchJob = scope.launch {
            if (debounce) delay(DEBOUNCE_MS)
            _state.update {
                if (it.query != q) return@update it
                it.copy(loading = true, loadingMore = false, error = null)
            }
            val page = fetchPage(q, cursor = null)
            if (_state.value.query != q) return@launch
            if (page == null) {
                // No old cursor survives a failed first page, so Retry fetches this search again.
                _state.update { if (it.query != q) it else it.copy(loading = false, nextCursor = null, error = OFFLINE_ERROR) }
                return@launch
            }
            val (fetched, cursor) = page
            val previous = _state.value.entries.associateBy { it.id }
            val merged = fetched.map { item -> keepChoice(previous[item.id] ?: remembered[item.id], item) }
            merged.forEach { remembered[it.id] = it }
            _state.update {
                if (it.query != q) return@update it
                it.copy(entries = merged, nextCursor = cursor, loading = false, error = null)
            }
            if (q.isDefault) {
                cacheTimestampMs = clock()
                saveCache()
            }
        }
    }

    /** Appends the next page of the current search; no-op without a next page or while loading. */
    fun loadMore() {
        val s = _state.value
        val cursor = s.nextCursor ?: return
        if (s.loading || s.loadingMore) return
        _state.update { it.copy(loadingMore = true) }
        moreJob = scope.launch {
            val page = fetchPage(s.query, cursor)
            _state.update { cur ->
                if (cur.query != s.query || cur.nextCursor != cursor) return@update cur.copy(loadingMore = false)
                if (page == null) return@update cur.copy(loadingMore = false, error = OFFLINE_ERROR)
                val ids = cur.entries.mapTo(HashSet()) { it.id }
                val added = page.first.filter { it.id !in ids }.map { keepChoice(remembered[it.id], it) }
                added.forEach { remembered[it.id] = it }
                cur.copy(
                    entries = cur.entries + added,
                    nextCursor = page.second,
                    loadingMore = false,
                    error = null,
                )
            }
        }
    }

    /** Picks [fileName] (one of the entry's [HfCatalogEntry.files]) as the file to download for [id]. */
    fun chooseFile(id: String, fileName: String) {
        _state.update { cur ->
            cur.copy(
                entries = cur.entries.map { e ->
                    if (e.id != id || fileName !in e.files || e.fileName == fileName) {
                        e
                    } else {
                        e.copy(
                            fileName = fileName,
                            downloadUrl = net.hfDownloadUrl(e.id, e.sha, fileName),
                            quantization = net.hfQuantLabel(fileName),
                            sizeBytes = null,
                            sha256 = null,
                        ).also { remembered[it.id] = it }
                    }
                },
            )
        }
        if (_state.value.query.isDefault) scope.launch { saveCache() }
    }

    /** Lazily fetches size and SHA-256 for [id]'s chosen file; returns the updated entry or null if the lookup failed. */
    suspend fun fetchFileInfo(id: String): HfCatalogEntry? {
        val entry = _state.value.entries.firstOrNull { it.id == id } ?: return null
        if (entry.sizeBytes != null && entry.sha256 != null) return entry

        val info = try {
            withContext(io) { net.fetchHfFileInfo(entry.id, entry.sha, entry.fileName, token()) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }

        val updated = entry.copy(
            sizeBytes = info.sizeBytes?.toLong() ?: entry.sizeBytes,
            sha256 = info.sha256 ?: entry.sha256,
        )
        var applied = false
        _state.update { current ->
            val next = current.entries.map {
                if (it.id == id && it.fileName == entry.fileName) {
                    applied = true
                    updated
                } else {
                    it
                }
            }
            current.copy(entries = next)
        }
        if (applied) remembered[id] = updated
        if (applied && _state.value.query.isDefault) saveCache()
        return updated.takeIf { applied }
    }

    private suspend fun fetchPage(q: HfQuery, cursor: String?): Pair<List<HfCatalogEntry>, String?>? = try {
        withContext(io) {
            val page = net.hfSearch(q.toFfi(), cursor, token())
            page.entries.map { it.toEntry() } to page.nextCursor
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        null
    }

    private suspend fun saveCache() = cacheLock.withLock {
        val s = _state.value
        if (!s.query.isDefault) return@withLock
        val ts = cacheTimestampMs.takeIf { it > 0L } ?: clock()
        withContext(io) { writeCache(HfCatalogCache(ts, s.entries, s.nextCursor)) }
    }

    private fun readCache(): HfCatalogCache? {
        if (!cacheFile.isFile) return null
        return runCatching { json.decodeFromString<HfCatalogCache>(cacheFile.readText()) }.getOrNull()
    }

    private fun writeCache(cache: HfCatalogCache) {
        runCatching {
            cacheFile.parentFile?.mkdirs()
            val tmp = File(cacheFile.parentFile, "${cacheFile.name}.tmp")
            tmp.writeText(json.encodeToString(cache))
            if (!tmp.renameTo(cacheFile)) {
                cacheFile.writeText(tmp.readText())
                tmp.delete()
            }
        }
    }

    companion object {
        internal const val OFFLINE_ERROR = "Can't load the model list. Check your connection."
        private const val CACHE_TTL_MS = 24L * 60 * 60 * 1000
        private const val DEBOUNCE_MS = 400L
        private val json = Json { ignoreUnknownKeys = true }
    }
}

/** Keeps the user's file choice and its looked-up size when the same commit comes back. */
private fun keepChoice(prev: HfCatalogEntry?, item: HfCatalogEntry): HfCatalogEntry {
    if (prev == null || prev.sha != item.sha) return item
    if (prev.fileName != item.fileName && prev.fileName in item.files) {
        return item.copy(
            fileName = prev.fileName,
            downloadUrl = prev.downloadUrl,
            quantization = prev.quantization,
            sizeBytes = prev.sizeBytes,
            sha256 = prev.sha256,
        )
    }
    return item.copy(sizeBytes = prev.sizeBytes ?: item.sizeBytes, sha256 = prev.sha256 ?: item.sha256)
}

private fun HfQuery.toFfi(): FfiHfSearchQuery = FfiHfSearchQuery(
    text = text,
    sort = when (sort) {
        HfSort.Trending -> FfiHfSort.TRENDING
        HfSort.Downloads -> FfiHfSort.DOWNLOADS
        HfSort.Likes -> FfiHfSort.LIKES
        HfSort.Updated -> FfiHfSort.UPDATED
    },
    author = author,
    pipelineTag = pipelineTag,
    tags = tags,
)

private fun FfiHfCatalogEntry.toEntry(): HfCatalogEntry = HfCatalogEntry(
    id = id,
    name = name,
    sha = sha,
    fileName = fileName,
    downloadUrl = downloadUrl,
    downloads = downloads.toLong(),
    likes = likes.toLong(),
    lastModified = lastModified,
    tags = tags,
    vision = features.vision,
    audioInput = features.audioInput,
    reasoning = features.reasoning,
    tools = features.tools,
    longContext = features.longContext,
    moe = features.moe,
    quantization = features.quantization,
    contextWindow = features.contextWindow?.toInt(),
    languages = features.languages,
    needsSignIn = features.needsSignIn,
    tested = tested,
    files = files,
)
