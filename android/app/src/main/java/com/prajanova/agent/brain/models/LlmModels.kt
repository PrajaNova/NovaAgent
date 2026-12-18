package com.prajanova.agent.brain.models

import com.prajanova.agent.voice.models.DownloadException
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.ResumableFetch
import com.prajanova.agent.voice.models.deletePart
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Downloads registry models to `<root>/<folder>/<file name from the link>` (partial: `<root>/<folder>.part`).
 * `<folder>/.verified` marks a finished install: the SHA-256 for built-ins (checked), `size:<bytes>` for added
 * models (Ready once the file is the size the server announced). A Hugging Face token goes only to
 * `huggingface.co`; OkHttp drops `Authorization` when a redirect changes host (Hugging Face → its CDN).
 */
class LlmModels internal constructor(
    private val rootDir: File,
    private val fetch: ResumableFetch,
    private val registry: ModelRegistry,
    private val io: CoroutineDispatcher,
    private val availableBytes: (File) -> Long = { it.usableSpace },
    private val builtIns: List<LlmModel> = BuiltInModels.all,
) {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val states = ConcurrentHashMap<String, MutableStateFlow<ModelState>>()
    private val inFlight = ConcurrentHashMap<String, Deferred<Unit>>()
    private val lock = Mutex()

    /** Starts as Missing and turns Ready after an on-disk check, so a fresh caller sees existing installs. */
    fun state(id: String): StateFlow<ModelState> = flow(id).asStateFlow()

    /** The installed model file, or null when it isn't fully downloaded (and verified, for built-ins). */
    suspend fun readyFile(id: String): File? {
        val model = model(id) ?: return null
        return withContext(io) {
            val file = File(File(rootDir, model.folder), fileName(model))
            val ready = file.isFile && runCatching { marker(file.parentFile!!).readText().trim() }.getOrNull()
                ?.let { it == expectedMarker(model, file.length()) } == true
            val state = flow(id)
            if (ready && state.value !is ModelState.Ready) state.value = ModelState.Ready(file.parentFile!!)
            if (!ready && state.value is ModelState.Ready) state.value = ModelState.Missing
            file.takeIf { ready }
        }
    }

    /** Room for the file plus 10%; true when the size isn't known yet (the server will tell). */
    suspend fun freeSpaceOk(id: String): Boolean = withContext(io) {
        val size = model(id)?.sizeBytes ?: return@withContext true
        val probe = rootDir.takeIf { it.exists() } ?: rootDir.parentFile ?: rootDir
        availableBytes(probe) >= requiredBytes(size)
    }

    /** Downloads (resuming a `.part`) unless already Ready; a second call while running waits for the first. */
    suspend fun download(id: String) {
        if (readyFile(id) != null) return
        val model = model(id) ?: return
        val job = lock.withLock {
            inFlight[id]?.takeIf { it.isActive } ?: scope.async { downloadInternal(model) }.also { created ->
                inFlight[id] = created
                created.invokeOnCompletion { inFlight.remove(id, created) }
            }
        }
        job.await()
    }

    /** The model's size: known already, or asked of the server (HEAD) and recorded; null if it won't say. */
    suspend fun probeSize(id: String): Long? {
        val model = model(id) ?: return null
        model.sizeBytes?.let { return it }
        val size = fetch.size(model.url, authHeaders(model)) ?: return null
        registry.recordSize(id, size)
        return size
    }

    /** Stops a download; the `.part` stays, so the next [download] resumes. */
    suspend fun cancel(id: String) {
        lock.withLock { inFlight[id]?.cancelAndJoin() }
    }

    /** Stops any download and deletes the model's folder and `.part`; works after [ModelRegistry.remove] too. */
    suspend fun delete(id: String) {
        if (!SAFE_ID.matches(id)) return
        val folder = llmFolder(id)
        lock.withLock {
            inFlight[id]?.cancelAndJoin()
            withContext(io) {
                File(rootDir, folder).deleteRecursively()
                deletePart(File(rootDir, "$folder.part"))
            }
            flow(id).value = ModelState.Missing
        }
    }

    private suspend fun downloadInternal(model: LlmModel) {
        val state = flow(model.id)
        if (!freeSpaceOk(model.id)) {
            val mb = ceil(requiredBytes(model.sizeBytes ?: 0L) / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            state.value = ModelState.Failed("Needs $mb MB free", retryable = true)
            return
        }
        val part = partFile(model)
        try {
            val result = fetch.fetch(model.url, part, authHeaders(model)) { bytes, total ->
                state.value = ModelState.Downloading(bytes, total ?: model.sizeBytes ?: 0L)
            }
            val marker = if (model.sha256 != null) {
                val hash = fetch.sha256(part)
                if (!hash.equals(model.sha256, ignoreCase = true)) {
                    deletePart(part)
                    state.value = ModelState.Failed("SHA-256 mismatch", retryable = true)
                    return
                }
                hash
            } else {
                val total = result.total
                if (total == null) {
                    deletePart(part)
                    state.value = ModelState.Failed("The server didn't say how big the file is", retryable = true)
                    return
                }
                registry.recordSize(model.id, total)
                "size:$total"
            }
            withContext(io) {
                val dir = File(rootDir, model.folder)
                dir.deleteRecursively()
                dir.mkdirs()
                Files.move(part.toPath(), File(dir, fileName(model)).toPath(), StandardCopyOption.REPLACE_EXISTING)
                deletePart(part)
                marker(dir).writeText(marker) // last: the marker is what makes it Ready
            }
            state.value = ModelState.Ready(File(rootDir, model.folder))
        } catch (e: CancellationException) {
            if (state.value !is ModelState.Ready) state.value = ModelState.Missing
            throw e
        } catch (e: DownloadException) {
            state.value = ModelState.Failed(e.message ?: "Download failed", e.retryable)
        } catch (e: Exception) {
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = true)
        }
    }

    private fun flow(id: String): MutableStateFlow<ModelState> {
        states[id]?.let { return it }
        val created = MutableStateFlow<ModelState>(ModelState.Missing)
        return states.putIfAbsent(id, created) ?: created.also { scope.launch { readyFile(id) } }
    }

    private suspend fun model(id: String): LlmModel? =
        builtIns.firstOrNull { it.id == id } ?: registry.models.first().firstOrNull { it.id == id }

    private fun expectedMarker(model: LlmModel, length: Long): String =
        model.sha256?.lowercase() ?: "size:$length"

    private fun partFile(model: LlmModel) = File(rootDir, "${model.folder}.part")

    /** `Authorization` only for `huggingface.co` links with a saved token. */
    private fun authHeaders(model: LlmModel): Map<String, String> {
        val token = if (model.url.toHttpUrlOrNull()?.host == HF_HOST) registry.token(model.id) else null
        return token?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()
    }

    private fun marker(dir: File) = File(dir, VERIFIED_MARKER)

    private fun requiredBytes(size: Long): Long = ceil(size * SPACE_MULTIPLIER).toLong()

    private companion object {
        const val HF_HOST = "huggingface.co"
        val SAFE_ID = Regex("[A-Za-z0-9_-]+")
        const val VERIFIED_MARKER = ".verified"
        const val SPACE_MULTIPLIER = 1.1
        const val BYTES_PER_MIB = 1024.0 * 1024.0

        /** The link's last path segment (the registry only accepts links ending in `.litertlm`). */
        fun fileName(model: LlmModel): String =
            model.url.substringBefore('#').substringBefore('?').substringAfterLast('/')
    }
}
