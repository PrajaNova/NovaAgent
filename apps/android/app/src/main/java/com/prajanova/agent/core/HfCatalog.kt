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
import kotlinx.serialization.Transient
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
    /** The file the catalog picked by default (for the "Recommended" badge). */
    val defaultFileName: String? = null,
    /** Sizes discovered so far for individual files in [files]. */
    val fileSizes: Map<String, Long> = emptyMap(),
    /** GGUF architecture reported by Hugging Face (e.g. `qwen35`, `llama`). */
    val architecture: String = "",
    /** Parameter count from `gguf.total` when reported by Hugging Face. */
    val parameterCount: Long? = null,
    /** Recommended GGUF file picked when a `recommendedOnly` page arrived (not persisted). */
    @Transient
    val recommendedFileName: String? = null,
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

/** A Hugging Face search, sent to the Rust `source-hf` search. */
@Serializable
data class HfQuery(
    val text: String = "",
    val sort: HfSort = HfSort.Trending,
    val author: String? = null,
    /** Optional upper bound on GGUF parameter count sent to Hugging Face as `num_parameters`. */
    val maxParameters: Long? = null,
    /** When true, keeps only entries recommended by the Rust rule and selects the recommended file. */
    val recommendedOnly: Boolean = false,
) {
    /** True when this is the plain, unfiltered default search. */
    val isDefault: Boolean get() = normalized() == HfQuery()

    /** Trimmed text and author, so "qwen " and "qwen" are one search. */
    fun normalized(): HfQuery = copy(
        text = text.trim(),
        author = author?.trim()?.takeIf { it.isNotEmpty() },
        maxParameters = maxParameters?.takeIf { it > 0L },
    )
}

/** Result of a single background file-info lookup, applied in a batch by [HfCatalogRepository.applyFileInfos]. */
data class HfFileInfoUpdate(
    val id: String,
    val fileName: String,
    val sizeBytes: Long?,
    val sha256: String?,
)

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
    /** Returns the recommended GGUF file for this phone, or null if the model is not recommended. */
    private val recommendedFile: (architecture: String?, parameterCount: Long?, files: List<String>) -> String? = { _, _, _ -> null },
) {
    private val _state = MutableStateFlow(HfCatalogState())
    val state: StateFlow<HfCatalogState> = _state.asStateFlow()

    /** File choices and looked-up sizes by repo, kept across searches. */
    private val remembered = java.util.concurrent.ConcurrentHashMap<String, HfCatalogEntry>()

    /** Memoized `recommendedFile` result keyed by (repo id, commit sha). */
    private val recommendedCache = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, CachedRecommendation>()

    private val cacheLock = Mutex()
    private val saveCacheLock = Any()
    private var saveCacheJob: Job? = null
    private var started = false
    private var searchJob: Job? = null
    private var moreJob: Job? = null
    @Volatile
    private var cacheTimestampMs: Long = 0L

    fun ensureLoaded() {
        if (started) return
        started = true
        scope.launch {
            val q = _state.value.query
            val cached = withContext(io) { readCache() }
            if (cached != null && q.isDefault) {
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

    /** Searches for [query] (debounced for typing); the list empties at once, so no old card is tapped or dropped while loading. */
    fun search(query: HfQuery, debounce: Boolean = true) {
        val q = query.normalized()
        if (q == _state.value.query) return
        _state.update {
            it.copy(query = q, entries = emptyList(), nextCursor = null, loading = true, loadingMore = false, error = null)
        }
        startSearch(q, debounce = debounce)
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
            val filtered = if (q.recommendedOnly) fetched.mapNotNull(::applyRecommendation) else fetched
            val merged = filtered.map { item ->
                keepChoice(previous[item.id] ?: remembered[item.id], item, preferItemFile = q.recommendedOnly)
            }
            merged.forEach { remembered[it.id] = it }
            _state.update {
                if (it.query != q) return@update it
                it.copy(entries = merged, nextCursor = cursor, loading = false, error = null)
            }
            if (q.isDefault) {
                cacheTimestampMs = clock()
                scheduleSaveCache()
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
                val rawAdded = page.first.filter { it.id !in ids }
                val filtered = if (s.query.recommendedOnly) rawAdded.mapNotNull(::applyRecommendation) else rawAdded
                val added = filtered.map { keepChoice(remembered[it.id], it, preferItemFile = s.query.recommendedOnly) }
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

    /** Quant label parsed from a GGUF file name via Rust `source-hf`. */
    fun quantLabel(fileName: String): String? = net.hfQuantLabel(fileName)

    /** Picks [fileName] (one of the entry's [HfCatalogEntry.files]) as the file to download for [id]. */
    fun chooseFile(id: String, fileName: String) {
        _state.update { cur ->
            cur.copy(
                entries = cur.entries.map { e ->
                    if (e.id != id || fileName !in e.files || e.fileName == fileName) {
                        e
                    } else {
                        selectFile(e, fileName).also { remembered[it.id] = it }
                    }
                },
            )
        }
        if (_state.value.query.isDefault) scheduleSaveCache()
    }

    private fun applyRecommendation(entry: HfCatalogEntry): HfCatalogEntry? {
        val picked = cachedRecommendedFile(entry) ?: return null
        val withRec = if (entry.recommendedFileName == picked) entry else entry.copy(recommendedFileName = picked)
        return if (withRec.fileName == picked) withRec else selectFile(withRec, picked)
    }

    private fun cachedRecommendedFile(entry: HfCatalogEntry): String? {
        val key = entry.id to entry.sha
        recommendedCache[key]?.let { return it.fileName }
        val picked = recommendedFile(entry.architecture, entry.parameterCount, entry.files)
        recommendedCache[key] = CachedRecommendation(picked)
        return picked
    }

    private fun selectFile(e: HfCatalogEntry, fileName: String): HfCatalogEntry {
        val knownSizes = if (e.sizeBytes != null) e.fileSizes + (e.fileName to e.sizeBytes) else e.fileSizes
        return e.copy(
            fileName = fileName,
            downloadUrl = net.hfDownloadUrl(e.id, e.sha, fileName),
            quantization = net.hfQuantLabel(fileName),
            sizeBytes = knownSizes[fileName],
            sha256 = null,
            defaultFileName = e.defaultFileName ?: e.fileName,
            fileSizes = knownSizes,
        )
    }

    /** Returns a previously seen entry for [id] from the in-memory cache, if any. */
    fun cachedEntry(id: String): HfCatalogEntry? =
        remembered[id] ?: remembered.entries.firstOrNull { it.key.equals(id, ignoreCase = true) }?.value

    /** Fetches a single repo's Hub metadata into the in-memory cache without changing [state]. */
    suspend fun lookupRepo(repoId: String): HfCatalogEntry? {
        cachedEntry(repoId)?.let { return it }
        val author = repoId.substringBefore('/', missingDelimiterValue = "").trim()
        val repoName = repoId.substringAfter('/', missingDelimiterValue = "").trim()
        if (author.isEmpty() || repoName.isEmpty()) return null
        val page = fetchPage(HfQuery(text = repoName, author = author), cursor = null) ?: return null
        val entry = page.first.firstOrNull { it.id.equals(repoId, ignoreCase = true) } ?: return null
        remembered[entry.id] = entry
        return entry
    }

    /** Fetches file size & SHA-256 without mutating [state], so callers can batch updates with [applyFileInfos]. */
    suspend fun loadFileInfo(id: String, sha: String, fileName: String): HfFileInfoUpdate? {
        val info = try {
            withContext(io) { net.fetchHfFileInfo(id, sha, fileName, token()) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }
        return HfFileInfoUpdate(id, fileName, info.sizeBytes?.toLong(), info.sha256)
    }

    /** Applies a batch of [HfFileInfoUpdate]s in a single state update and at most one cache write. */
    suspend fun applyFileInfos(updates: List<HfFileInfoUpdate>) {
        if (updates.isEmpty()) return
        val byId = updates.associateBy { it.id }
        var anyApplied = false
        _state.update { current ->
            val next = current.entries.map { entry ->
                val u = byId[entry.id] ?: return@map entry
                if (u.fileName != entry.fileName) return@map entry
                val fetchedSize = u.sizeBytes ?: entry.sizeBytes
                val fetchedSha = u.sha256 ?: entry.sha256
                if (fetchedSize == entry.sizeBytes && fetchedSha == entry.sha256) return@map entry
                anyApplied = true
                val updatedSizes = if (fetchedSize != null) entry.fileSizes + (entry.fileName to fetchedSize) else entry.fileSizes
                entry.copy(sizeBytes = fetchedSize, sha256 = fetchedSha, fileSizes = updatedSizes)
                    .also { remembered[it.id] = it }
            }
            if (anyApplied) current.copy(entries = next) else current
        }
        if (anyApplied && _state.value.query.isDefault) scheduleSaveCache()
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

        val fetchedSize = info.sizeBytes?.toLong() ?: entry.sizeBytes
        val updatedSizes = if (fetchedSize != null) entry.fileSizes + (entry.fileName to fetchedSize) else entry.fileSizes
        val updated = entry.copy(
            sizeBytes = fetchedSize,
            sha256 = info.sha256 ?: entry.sha256,
            fileSizes = updatedSizes,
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
        if (applied && _state.value.query.isDefault) scheduleSaveCache()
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

    private fun scheduleSaveCache() {
        if (!_state.value.query.isDefault) return
        synchronized(saveCacheLock) {
            saveCacheJob?.cancel()
            saveCacheJob = scope.launch(io) {
                delay(SAVE_CACHE_DEBOUNCE_MS)
                saveCache()
            }
        }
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
        private const val SAVE_CACHE_DEBOUNCE_MS = 2_000L
        private val json = Json { ignoreUnknownKeys = true }
    }
}

private class CachedRecommendation(val fileName: String?)

/** Keeps the user's file choice and its looked-up size when the same commit comes back. */
private fun keepChoice(prev: HfCatalogEntry?, item: HfCatalogEntry, preferItemFile: Boolean): HfCatalogEntry {
    if (prev == null || prev.sha != item.sha) return item
    val mergedSizes = item.fileSizes + prev.fileSizes
    val defaultFile = prev.defaultFileName ?: item.defaultFileName ?: item.fileName
    val recommended = item.recommendedFileName ?: prev.recommendedFileName
    if (prev.fileName != item.fileName) {
        if (preferItemFile) {
            return item.copy(
                sizeBytes = mergedSizes[item.fileName] ?: item.sizeBytes,
                sha256 = item.sha256,
                defaultFileName = defaultFile,
                fileSizes = mergedSizes,
                recommendedFileName = recommended,
            )
        }
        if (prev.fileName in item.files) {
            return item.copy(
                fileName = prev.fileName,
                downloadUrl = prev.downloadUrl,
                quantization = prev.quantization,
                sizeBytes = prev.sizeBytes,
                sha256 = prev.sha256,
                defaultFileName = defaultFile,
                fileSizes = mergedSizes,
                recommendedFileName = recommended,
            )
        }
    }
    return item.copy(
        sizeBytes = prev.sizeBytes ?: item.sizeBytes,
        sha256 = prev.sha256 ?: item.sha256,
        defaultFileName = defaultFile,
        fileSizes = mergedSizes,
        recommendedFileName = recommended,
    )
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
    pipelineTag = null,
    tags = emptyList(),
    maxParameters = maxParameters?.takeIf { it > 0L }?.toULong(),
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
    defaultFileName = fileName,
    architecture = architecture,
    parameterCount = parameterCount?.toLong(),
)
