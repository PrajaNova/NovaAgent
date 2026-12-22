package com.prajanova.agent.core

import java.io.File
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

@Serializable
private data class HfCatalogCache(
    val fetchedAtMs: Long,
    val entries: List<HfCatalogEntry>,
)

data class HfCatalogState(
    val entries: List<HfCatalogEntry> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
)

/**
 * Loads and caches the Hugging Face `.gguf` catalog via Rust `source-hf`.
 * Shows the 24h JSON cache at once and refreshes in the background when missing or stale.
 */
class HfCatalogRepository(
    private val cacheFile: File,
    private val scope: CoroutineScope,
    private val net: NetClient = NetClient(null),
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _state = MutableStateFlow(HfCatalogState())
    val state: StateFlow<HfCatalogState> = _state.asStateFlow()

    private val loadLock = Mutex()
    private var started = false
    private var refreshJob: Job? = null
    private var cacheTimestampMs: Long = 0L

    fun ensureLoaded() {
        if (started) return
        started = true
        scope.launch {
            val cached = withContext(io) { readCache() }
            if (cached != null) {
                cacheTimestampMs = cached.fetchedAtMs
                _state.update { it.copy(entries = cached.entries, error = null) }
                if (clock() - cached.fetchedAtMs < CACHE_TTL_MS) return@launch
            }
            refresh()
        }
    }

    fun refresh() {
        if (refreshJob?.isActive == true) return
        refreshJob = scope.launch {
            loadLock.withLock {
                _state.update { it.copy(loading = true, error = null) }
                val fetched = try {
                    withContext(io) {
                        net.fetchHfCatalog().map { it.toEntry() }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    null
                }

                if (fetched != null) {
                    val existingById = _state.value.entries.associateBy { it.id }
                    val merged = fetched.map { item ->
                        val prev = existingById[item.id]
                        if (prev != null && prev.sha == item.sha) {
                            item.copy(
                                sizeBytes = prev.sizeBytes ?: item.sizeBytes,
                                sha256 = prev.sha256 ?: item.sha256,
                            )
                        } else {
                            item
                        }
                    }
                    val now = clock()
                    cacheTimestampMs = now
                    withContext(io) { writeCache(HfCatalogCache(now, merged)) }
                    _state.value = HfCatalogState(entries = merged, loading = false, error = null)
                } else {
                    _state.update { current ->
                        current.copy(
                            loading = false,
                            error = if (current.entries.isEmpty()) OFFLINE_ERROR else null,
                        )
                    }
                }
            }
        }
    }

    /** Lazily fetches size and SHA-256 for [id]; returns the updated entry or null if the lookup failed. */
    suspend fun fetchFileInfo(id: String): HfCatalogEntry? {
        val entry = _state.value.entries.firstOrNull { it.id == id } ?: return null
        if (entry.sizeBytes != null && entry.sha256 != null) return entry

        val info = try {
            withContext(io) { net.fetchHfFileInfo(entry.id, entry.sha, entry.fileName) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            return null
        }

        val updated = entry.copy(
            sizeBytes = info.sizeBytes?.toLong() ?: entry.sizeBytes,
            sha256 = info.sha256 ?: entry.sha256,
        )
        _state.update { current ->
            val next = current.entries.map { if (it.id == id) updated else it }
            current.copy(entries = next)
        }
        val entriesSnapshot = _state.value.entries
        val ts = cacheTimestampMs.takeIf { it > 0L } ?: clock()
        withContext(io) { writeCache(HfCatalogCache(ts, entriesSnapshot)) }
        return updated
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
        private val json = Json { ignoreUnknownKeys = true }
    }
}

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
)
