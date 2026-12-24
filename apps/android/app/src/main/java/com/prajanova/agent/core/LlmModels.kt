package com.prajanova.agent.core

import com.prajanova.agent.voice.models.ModelState
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.CancelToken
import uniffi.nova_ffi.DownloadListener
import uniffi.nova_ffi.FfiDownloadException
import uniffi.nova_ffi.LlmInstallArgs
import uniffi.nova_ffi.NetClient
import uniffi.nova_ffi.netDeletePart

/** Receives model download progress and outcome updates for UI/notifications. */
interface ModelDownloadNotifier {
    fun onProgress(modelId: String, modelName: String, bytes: Long, totalBytes: Long)
    fun onReady(modelId: String, modelName: String)
    fun onFailed(modelId: String, modelName: String, reason: String)
    fun onCancel(modelId: String)

    object NoOp : ModelDownloadNotifier {
        override fun onProgress(modelId: String, modelName: String, bytes: Long, totalBytes: Long) = Unit
        override fun onReady(modelId: String, modelName: String) = Unit
        override fun onFailed(modelId: String, modelName: String, reason: String) = Unit
        override fun onCancel(modelId: String) = Unit
    }
}

/**
 * Downloads registry models to `<root>/<folder>/<file name from the link>` (partial: `<root>/<folder>.part`)
 * via Rust `nova-net`. `<folder>/.verified` marks a finished install: the SHA-256 for built-ins (checked),
 * `size:<bytes>` for added models (Ready once the file is the size the server announced).
 * A model with a [LlmModel.projector] also needs `<folder>/mmproj.gguf` with `<folder>/mmproj.verified`
 * (its SHA-256); it downloads after the model through `<root>/<folder>.mmproj/` (partial:
 * `<root>/<folder>.mmproj.part`), and the model is Ready only when both files are verified.
 */
class LlmModels internal constructor(
    private val rootDir: File,
    private val registry: ModelRegistry,
    private val io: CoroutineDispatcher,
    private val availableBytes: (File) -> Long = { it.usableSpace },
    private val builtIns: List<LlmModel> = BuiltInModels.all,
    private val net: NetClient = NetClient(null),
    private val notifier: ModelDownloadNotifier = ModelDownloadNotifier.NoOp,
    private val newCancelToken: () -> CancelToken = ::CancelToken,
    /** Downloads and verifies one file (Rust `nova-net`); blocking. */
    private val installFile: (LlmInstallArgs, CancelToken, DownloadListener) -> ULong? =
        { args, token, listener -> net.installLlmModel(args, token, listener) },
) {
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val states = ConcurrentHashMap<String, MutableStateFlow<ModelState>>()
    private val inFlight = ConcurrentHashMap<String, Deferred<Unit>>()
    private val lock = Mutex()

    /** Starts as Missing and turns Ready after an on-disk check, so a fresh caller sees existing installs. */
    fun state(id: String): StateFlow<ModelState> = flow(id).asStateFlow()

    /**
     * The installed model file, or null when it isn't fully downloaded (and verified, for built-ins), or its
     * projector isn't.
     */
    suspend fun readyFile(id: String): File? {
        val model = model(id) ?: return null
        return withContext(io) {
            val file = File(File(rootDir, model.folder), fileName(model))
            val ready = modelFileReady(model) && projectorReady(model)
            val state = flow(id)
            if (ready && state.value !is ModelState.Ready) state.value = ModelState.Ready(file.parentFile!!)
            if (!ready && state.value is ModelState.Ready) state.value = ModelState.Missing
            file.takeIf { ready }
        }
    }

    /** Room for the files still missing plus 10%; true when a size isn't known yet (the server will tell). */
    suspend fun freeSpaceOk(id: String): Boolean = withContext(io) {
        val model = model(id) ?: return@withContext true
        if (model.sizeBytes == null) return@withContext true
        val size = missingFiles(model).sumOf { it.sizeBytes }
        val probe = rootDir.takeIf { it.exists() } ?: rootDir.parentFile ?: rootDir
        availableBytes(probe) >= requiredBytes(size)
    }

    /** The files of [id] still to download, in download order (the model, then its projector). */
    internal suspend fun missingFiles(id: String): List<ModelFile> {
        val model = model(id) ?: return emptyList()
        return withContext(io) { missingFiles(model) }
    }

    private fun missingFiles(model: LlmModel): List<ModelFile> = buildList {
        if (!modelFileReady(model)) add(ModelFile(model.url, model.sha256.orEmpty(), model.sizeBytes ?: 0L))
        val projector = model.projector
        if (projector != null && !projectorReady(model)) add(projector)
    }

    private fun modelFileReady(model: LlmModel): Boolean {
        val file = File(File(rootDir, model.folder), fileName(model))
        val length = file.length()
        val sizeOk = model.sizeBytes == null || length == model.sizeBytes
        return file.isFile && sizeOk && runCatching { marker(file.parentFile!!).readText().trim() }.getOrNull()
            ?.let { it == expectedMarker(model, length) } == true
    }

    private fun projectorReady(model: LlmModel): Boolean {
        val projector = model.projector ?: return true
        val dir = File(rootDir, model.folder)
        val file = File(dir, PROJECTOR_FILE)
        return file.isFile && file.length() == projector.sizeBytes &&
            runCatching { File(dir, PROJECTOR_MARKER).readText().trim() }.getOrNull()
                ?.equals(projector.sha256, ignoreCase = true) == true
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
        val size = withContext(io) { net.probeSize(model.url, hfToken(model)) }?.toLong() ?: return null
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
                netDeletePart(File(rootDir, "$folder.part").path)
                File(rootDir, "$folder$PROJECTOR_STAGING").deleteRecursively()
                netDeletePart(File(rootDir, "$folder$PROJECTOR_STAGING.part").path)
            }
            flow(id).value = ModelState.Missing
            registry.installsChanged()
            notifier.onCancel(id)
        }
    }

    private suspend fun downloadInternal(model: LlmModel) {
        val state = flow(model.id)
        if (!freeSpaceOk(model.id)) {
            val mb = ceil(requiredBytes(model.sizeBytes ?: 0L) / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            val reason = "Needs $mb MB free"
            state.value = ModelState.Failed(reason, retryable = true)
            notifier.onFailed(model.id, model.name, reason)
            return
        }
        val dest = File(rootDir, model.folder)
        val modelMissing = withContext(io) { !modelFileReady(model) }
        val projector = model.projector?.takeIf { withContext(io) { !projectorReady(model) } }
        val knownTotal = (if (modelMissing) model.sizeBytes ?: 0L else 0L) + (projector?.sizeBytes ?: 0L)
        // Bytes of files already finished in this download, so progress runs once from 0 to the sum.
        var done = 0L
        var lastPct = -1
        val listener = object : DownloadListener {
            override fun onProgress(bytes: ULong, total: ULong?) {
                val downloaded = done + bytes.toLong()
                val totalBytes = if (knownTotal > 0L) knownTotal else total?.toLong() ?: 0L
                state.value = ModelState.Downloading(downloaded, totalBytes)
                if (totalBytes > 0L) {
                    val pct = ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100)
                    if (pct != lastPct) {
                        lastPct = pct
                        notifier.onProgress(model.id, model.name, downloaded, totalBytes)
                    }
                } else if (lastPct == -1) {
                    lastPct = -2
                    notifier.onProgress(model.id, model.name, downloaded, totalBytes)
                }
            }

            override fun onExtracting() = Unit
        }

        // One token per file: the guard cancels its token when the install ends, so a shared one would stop the next file.
        suspend fun install(args: LlmInstallArgs): ULong? = coroutineScope {
            val cancelToken = newCancelToken()
            val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    cancelToken.cancel()
                }
            }
            try {
                withContext(io) { installFile(args, cancelToken, listener) }
            } finally {
                guard.cancel()
            }
        }

        try {
            if (modelMissing) {
                // Installing the model replaces its folder, so it goes first and the projector joins it after.
                val total = install(
                    LlmInstallArgs(
                        url = model.url,
                        sha256 = model.sha256,
                        fileName = fileName(model),
                        hfToken = hfToken(model),
                        partPath = partFile(model).path,
                        destDir = dest.path,
                    ),
                )
                if (model.sha256 == null && total != null) {
                    registry.recordSize(model.id, total.toLong())
                }
                done += model.sizeBytes ?: total?.toLong() ?: 0L
            }
            if (projector != null) {
                val staging = File(rootDir, "${model.folder}$PROJECTOR_STAGING")
                install(
                    LlmInstallArgs(
                        url = projector.url,
                        sha256 = projector.sha256,
                        fileName = PROJECTOR_FILE,
                        hfToken = hfToken(model),
                        partPath = File(rootDir, "${model.folder}$PROJECTOR_STAGING.part").path,
                        destDir = staging.path,
                    ),
                )
                withContext(io) {
                    val target = File(dest, PROJECTOR_FILE)
                    target.delete()
                    if (!File(staging, PROJECTOR_FILE).renameTo(target)) error("Couldn't move the projector")
                    File(dest, PROJECTOR_MARKER).writeText(projector.sha256.lowercase())
                    staging.deleteRecursively()
                }
            }
            state.value = ModelState.Ready(dest)
            registry.installsChanged()
            notifier.onReady(model.id, model.name)
        } catch (e: CancellationException) {
            if (state.value !is ModelState.Ready) state.value = ModelState.Missing
            notifier.onCancel(model.id)
            throw e
        } catch (e: FfiDownloadException.Http) {
            state.value = ModelState.Failed(e.detail, e.retryable)
            notifier.onFailed(model.id, model.name, e.detail)
        } catch (e: FfiDownloadException.Io) {
            state.value = ModelState.Failed(e.detail, retryable = true)
            notifier.onFailed(model.id, model.name, e.detail)
        } catch (_: FfiDownloadException.Cancelled) {
            if (state.value !is ModelState.Ready) state.value = ModelState.Missing
            notifier.onCancel(model.id)
        } catch (e: Exception) {
            val reason = e.message ?: "Download failed"
            state.value = ModelState.Failed(reason, retryable = true)
            notifier.onFailed(model.id, model.name, reason)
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

    private fun hfToken(model: LlmModel): String? {
        val host = runCatching { URI(model.url).host }.getOrNull()
        return if (host == HF_HOST) registry.downloadToken(model.id) else null
    }

    private fun marker(dir: File) = File(dir, VERIFIED_MARKER)

    private fun requiredBytes(size: Long): Long = ceil(size * SPACE_MULTIPLIER).toLong()

    companion object {
        const val LLAMACPP_MIGRATION_NOTICE =
            "NovaAgent now runs models with llama.cpp. Download Qwen3.5 4B to continue."

        /**
         * Deletes `filesDir/voice/llm_*` folders containing any `.litertlm` file (plus matching `.part` files).
         * Returns true if at least one legacy folder was deleted. Safe to call at startup.
         */
        fun deleteLegacyLitertlm(filesDir: File): Boolean {
            val rootDir = File(filesDir, "voice")
            if (!rootDir.isDirectory) return false
            val dirs = rootDir.listFiles { f -> f.isDirectory && f.name.startsWith("llm_") } ?: return false
            var deleted = false
            for (dir in dirs) {
                val hasLitertlm = dir.listFiles()?.any { it.isFile && it.name.endsWith(".litertlm", ignoreCase = true) } == true
                if (hasLitertlm) {
                    dir.deleteRecursively()
                    File(rootDir, "${dir.name}.part").delete()
                    deleted = true
                }
            }
            return deleted
        }

        private const val HF_HOST = "huggingface.co"
        private val SAFE_ID = Regex("[A-Za-z0-9_-]+")
        private const val VERIFIED_MARKER = ".verified"
        /** The projector's name in the model folder: `nova-brain` loads `mmproj.gguf` next to the model. */
        const val PROJECTOR_FILE = "mmproj.gguf"
        private const val PROJECTOR_MARKER = "mmproj.verified"
        private const val PROJECTOR_STAGING = ".mmproj"
        private const val SPACE_MULTIPLIER = 1.1
        private const val BYTES_PER_MIB = 1024.0 * 1024.0

        /** The link's last path segment (the registry only accepts links ending in `.gguf`). */
        private fun fileName(model: LlmModel): String =
            model.url.substringBefore('#').substringBefore('?').substringAfterLast('/')
    }
}
