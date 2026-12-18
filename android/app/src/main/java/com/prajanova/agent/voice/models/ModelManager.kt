package com.prajanova.agent.voice.models

import android.content.Context
import android.os.Build
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.nova_ffi.CancelToken
import uniffi.nova_ffi.DownloadListener
import uniffi.nova_ffi.FfiDownloadException
import uniffi.nova_ffi.NetClient
import uniffi.nova_ffi.VoiceInstallArgs
import uniffi.nova_ffi.netDeletePart

/** Lifecycle state of a locally cached model. */
sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val bytes: Long, val total: Long) : ModelState
    data object Extracting : ModelState
    data class Ready(val dir: File) : ModelState
    data class Failed(val reason: String, val retryable: Boolean) : ModelState
}

/** Read-only view of model availability and download state for [com.prajanova.agent.voice.VoiceController]. */
interface VoiceModelStore {
    fun state(id: VoiceModelId): StateFlow<ModelState>
    suspend fun ready(id: VoiceModelId): File?
}

/** Download/delete controls exposed to Settings UI. */
interface VoiceModelActions : VoiceModelStore {
    suspend fun download(id: VoiceModelId)
    suspend fun downloadDefaults()
    suspend fun delete(id: VoiceModelId)
}

/**
 * Downloads (resumable), verifies (SHA-256), and installs (atomic move) on-device models into
 * `filesDir/voice/<id>` via Rust `nova-net`.
 */
class ModelManager(
    context: Context,
    private val io: CoroutineDispatcher,
    private val catalog: Map<VoiceModelId, VoiceModelSpec> = VoiceModels.byId,
    private val availableBytes: (File) -> Long = { it.usableSpace },
    private val requireHttps: Boolean = !"robolectric".equals(Build.FINGERPRINT, ignoreCase = true),
    private val net: NetClient = NetClient(null),
) : VoiceModelActions {
    private val filesDir: File = context.applicationContext.filesDir
    private val rootDir: File = File(filesDir, "voice")
    private val scope = CoroutineScope(SupervisorJob() + io)

    private val states: Map<VoiceModelId, MutableStateFlow<ModelState>> =
        VoiceModelId.entries.associateWith { MutableStateFlow<ModelState>(ModelState.Missing) }

    private val inFlight = ConcurrentHashMap<VoiceModelId, Deferred<Unit>>()
    private val locks = VoiceModelId.entries.associateWith { Mutex() }
    private val initStarted = AtomicBoolean(false)
    private val initDone = CompletableDeferred<Unit>()

    init {
        if (requireHttps) {
            for ((id, spec) in catalog) {
                val parsed = runCatching { URI(spec.url) }.getOrNull()
                require(parsed != null && parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank()) {
                    "Model $id URL must use HTTPS: ${spec.url}"
                }
            }
        }
    }

    override fun state(id: VoiceModelId): StateFlow<ModelState> {
        ensureInitializedAsync()
        return states.getValue(id).asStateFlow()
    }

    override suspend fun ready(id: VoiceModelId): File? {
        awaitInitialized()
        return withContext(io) {
            val dir = modelDir(id)
            val flow = states.getValue(id)
            if (isReadyDir(id, dir)) {
                if (flow.value !is ModelState.Ready) flow.value = ModelState.Ready(dir)
                dir
            } else {
                if (flow.value is ModelState.Ready) flow.value = ModelState.Missing
                null
            }
        }
    }

    suspend fun freeSpaceOk(id: VoiceModelId): Boolean = withContext(io) {
        val spec = catalog.getValue(id)
        val probe = if (rootDir.exists()) rootDir else filesDir.apply { mkdirs() }
        availableBytes(probe) >= requiredBytes(spec)
    }

    override suspend fun download(id: VoiceModelId) {
        if (ready(id) != null) return

        val job = locks.getValue(id).withLock {
            val dir = modelDir(id)
            if (withContext(io) { isReadyDir(id, dir) }) {
                states.getValue(id).value = ModelState.Ready(dir)
                return
            }
            val existing = inFlight[id]
            if (existing != null && existing.isActive) {
                existing
            } else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    downloadInternal(id)
                }
                inFlight[id] = created
                created.invokeOnCompletion { inFlight.remove(id, created) }
                created.start()
                created
            }
        }
        job.await()
    }

    override suspend fun downloadDefaults() {
        for (id in VoiceModels.defaults) {
            download(id)
        }
    }

    override suspend fun delete(id: VoiceModelId) {
        awaitInitialized()
        locks.getValue(id).withLock {
            val job = inFlight[id]
            if (job != null) {
                job.cancelAndJoin()
                inFlight.remove(id, job)
            }
            withContext(io) {
                modelDir(id).deleteRecursively()
                netDeletePart(partFile(id).path)
                tmpDir(id).deleteRecursively()
                states.getValue(id).value = ModelState.Missing
            }
        }
    }

    private fun ensureInitializedAsync() {
        if (initStarted.compareAndSet(false, true)) {
            scope.launch {
                try {
                    for (id in VoiceModelId.entries) {
                        locks.getValue(id).withLock {
                            val flow = states.getValue(id)
                            if (flow.value == ModelState.Missing && !inFlight.containsKey(id)) {
                                val dir = modelDir(id)
                                if (isReadyDir(id, dir)) {
                                    flow.value = ModelState.Ready(dir)
                                }
                            }
                        }
                    }
                } finally {
                    initDone.complete(Unit)
                }
            }
        }
    }

    private suspend fun awaitInitialized() {
        ensureInitializedAsync()
        initDone.await()
    }

    private suspend fun downloadInternal(id: VoiceModelId) {
        val spec = catalog.getValue(id)
        val state = states.getValue(id)
        val dest = modelDir(id)
        if (isReadyDir(id, dest)) {
            state.value = ModelState.Ready(dest)
            return
        }

        if (!freeSpaceOk(id)) {
            val neededMb = ceil(requiredBytes(spec) / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            state.value = ModelState.Failed("Needs $neededMb MB free", retryable = true)
            return
        }

        val part = partFile(id)
        val tmp = tmpDir(id)
        val cancelToken = CancelToken()
        val listener = object : DownloadListener {
            override fun onProgress(bytes: ULong, total: ULong?) {
                state.value = ModelState.Downloading(bytes.toLong(), total?.toLong() ?: spec.approxBytes)
            }

            override fun onExtracting() {
                state.value = ModelState.Extracting
            }
        }

        try {
            rootDir.mkdirs()
            val args = VoiceInstallArgs(
                url = spec.url,
                sha256 = spec.sha256,
                archive = spec.archive,
                keepPatterns = spec.keep.map { it.pattern },
                fileName = spec.fileName,
                approxBytes = spec.approxBytes.coerceAtLeast(0L).toULong(),
                partPath = part.path,
                tmpDir = tmp.path,
                destDir = dest.path,
            )
            coroutineScope {
                val guard = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        cancelToken.cancel()
                    }
                }
                try {
                    withContext(io) { net.installVoiceModel(args, cancelToken, listener) }
                } finally {
                    guard.cancel()
                }
            }
            state.value = ModelState.Ready(dest)
        } catch (e: CancellationException) {
            if (state.value !is ModelState.Ready) {
                state.value = ModelState.Missing
            }
            throw e
        } catch (e: FfiDownloadException.Http) {
            state.value = ModelState.Failed(e.detail, retryable = e.retryable)
        } catch (e: FfiDownloadException.Io) {
            state.value = ModelState.Failed(e.detail, retryable = true)
        } catch (_: FfiDownloadException.Cancelled) {
            if (state.value !is ModelState.Ready) {
                state.value = ModelState.Missing
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = true)
        } finally {
            if (state.value is ModelState.Downloading || state.value is ModelState.Extracting) {
                state.value = ModelState.Missing
            }
        }
    }

    /** Archives need the download plus the extracted files; a single file is moved (renamed) into place. */
    private fun requiredBytes(spec: VoiceModelSpec): Long =
        ceil(spec.approxBytes * if (spec.archive) SPACE_MULTIPLIER else SINGLE_FILE_SPACE_MULTIPLIER).toLong()

    private fun modelDir(id: VoiceModelId): File = File(rootDir, id.name.lowercase())

    private fun partFile(id: VoiceModelId): File = File(rootDir, "${id.name.lowercase()}.part")

    private fun tmpDir(id: VoiceModelId): File = File(rootDir, "${id.name.lowercase()}.tmp")

    private fun hasModelFiles(dir: File): Boolean =
        dir.isDirectory && (dir.listFiles()?.any { it.name != VERIFIED_MARKER } == true)

    private fun isReadyDir(id: VoiceModelId, dir: File): Boolean {
        val spec = catalog[id] ?: return false
        if (!hasModelFiles(dir)) return false
        val marker = File(dir, VERIFIED_MARKER)
        if (!marker.isFile) return false
        val recorded = runCatching { marker.readText().trim() }.getOrNull() ?: return false
        return recorded.equals(spec.sha256, ignoreCase = true)
    }

    private companion object {
        const val SPACE_MULTIPLIER = 2.2
        const val SINGLE_FILE_SPACE_MULTIPLIER = 1.1
        const val BYTES_PER_MIB = 1024.0 * 1024.0
        const val VERIFIED_MARKER = ".verified"
    }
}
