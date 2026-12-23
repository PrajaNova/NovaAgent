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

/** Combined lifecycle state of the offline voice pack (VAD + ASR + TTS). */
sealed interface PackState {
    data object Missing : PackState
    data object UpdateAvailable : PackState
    data class Downloading(val bytes: Long, val total: Long) : PackState
    data object Ready : PackState
    data class Failed(val reason: PackError) : PackState
}

/** Plain failure reason for [PackState.Failed]. */
sealed interface PackError {
    data class NoSpace(val neededMb: Long) : PackError
    data object NoConnection : PackError
    data object DownloadFailed : PackError

    fun userMessage(): String = when (this) {
        is NoSpace -> "Not enough space. Free up $neededMb MB and try again."
        NoConnection -> "No internet connection."
        DownloadFailed -> "Download failed. Try again."
    }
}

/** Read-only view of model availability and download state for [com.prajanova.agent.voice.VoiceController]. */
interface VoiceModelStore {
    fun state(id: VoiceModelId): StateFlow<ModelState>
    suspend fun ready(id: VoiceModelId): File?
    val pack: StateFlow<PackState> get() = MutableStateFlow(PackState.Missing)
    suspend fun packState(): PackState = pack.value
    /** The voice pack engine (Moonshine + Supertonic). */
    val speechPack: StateFlow<PackState> get() = MutableStateFlow(PackState.Missing)
    suspend fun speechPackState(): PackState = speechPack.value
}

/** Download/delete controls exposed to Settings UI. */
interface VoiceModelActions : VoiceModelStore {
    suspend fun download(id: VoiceModelId)
    suspend fun downloadDefaults()
    suspend fun delete(id: VoiceModelId)
    suspend fun downloadPack() {}
    suspend fun deletePack() {}
    suspend fun downloadSpeechPack() {}
    suspend fun deleteSpeechPack() {}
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

    /** Models downloaded and tracked together, with one combined [PackState]. */
    private inner class Bundle(val ids: List<VoiceModelId>, val legacyCountsAsUpdate: Boolean) {
        val state = MutableStateFlow<PackState>(PackState.Missing)
        val lock = Mutex()
        @Volatile var inFlight: Deferred<Unit>? = null
    }

    /** Needed by both voice engines: the VAD. */
    private val base = Bundle(VoiceModels.pack.filter { it in catalog }, legacyCountsAsUpdate = true)

    /** The voice pack engine: Moonshine and Supertonic, downloaded only when asked. */
    private val speech = Bundle(VoiceModels.speechPack.filter { it in catalog }, legacyCountsAsUpdate = false)

    override val pack: StateFlow<PackState>
        get() {
            ensureInitializedAsync()
            return base.state.asStateFlow()
        }

    override suspend fun packState(): PackState {
        awaitInitialized()
        return base.state.value
    }

    override val speechPack: StateFlow<PackState>
        get() {
            ensureInitializedAsync()
            return speech.state.asStateFlow()
        }

    override suspend fun speechPackState(): PackState {
        awaitInitialized()
        return speech.state.value
    }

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
                refreshPackStateIfIdle(base)
                refreshPackStateIfIdle(speech)
                return
            }
            val existing = inFlight[id]
            if (existing != null && existing.isActive) {
                existing
            } else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    downloadInternal(id)
                    Unit
                }
                inFlight[id] = created
                created.invokeOnCompletion { inFlight.remove(id, created) }
                created.start()
                created
            }
        }
        job.await()
        refreshPackStateIfIdle(base)
        refreshPackStateIfIdle(speech)
    }

    override suspend fun downloadDefaults() {
        downloadPack()
    }

    override suspend fun downloadPack() = downloadBundle(base)

    override suspend fun downloadSpeechPack() = downloadBundle(speech)

    override suspend fun deletePack() = deleteBundle(base)

    override suspend fun deleteSpeechPack() = deleteBundle(speech)

    private suspend fun downloadBundle(b: Bundle) {
        awaitInitialized()
        val job = b.lock.withLock {
            val existing = b.inFlight
            if (existing != null && existing.isActive) {
                existing
            } else {
                val created = scope.async(start = CoroutineStart.LAZY) {
                    downloadPackInternal(b)
                }
                b.inFlight = created
                created.invokeOnCompletion {
                    if (b.inFlight === created) b.inFlight = null
                }
                created.start()
                created
            }
        }
        job.await()
    }

    private suspend fun deleteBundle(b: Bundle) {
        awaitInitialized()
        val activePack = b.lock.withLock { b.inFlight }
        if (activePack != null) {
            activePack.cancelAndJoin()
        }
        for (id in b.ids) {
            delete(id)
        }
        b.state.value = PackState.Missing
    }

    /** Removes obsolete Whisper and Pocket TTS directories and temporary files from earlier versions. */
    fun deleteLegacy() {
        deleteLegacy(filesDir)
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
        refreshPackStateIfIdle(base)
        refreshPackStateIfIdle(speech)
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
                    refreshPackStateIfIdle(base)
                    refreshPackStateIfIdle(speech)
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

    private fun computeIdlePackState(b: Bundle): PackState {
        if (b.ids.isEmpty()) return PackState.Ready
        val readyCount = b.ids.count { isReadyDir(it, modelDir(it)) }
        return when {
            readyCount == b.ids.size -> PackState.Ready
            readyCount > 0 || (b.legacyCountsAsUpdate && hasLegacyDirs(rootDir)) -> PackState.UpdateAvailable
            else -> PackState.Missing
        }
    }

    private fun refreshPackStateIfIdle(b: Bundle) {
        if (b.inFlight?.isActive == true) return
        b.state.value = computeIdlePackState(b)
    }

    private suspend fun downloadPackInternal(b: Bundle) {
        val missing = withContext(io) {
            b.ids.filter { !isReadyDir(it, modelDir(it)) }
        }
        if (missing.isEmpty()) {
            b.state.value = PackState.Ready
            return
        }

        // Check total space for all missing pack models up front so we never leave a half-done pack.
        val totalNeeded = missing.sumOf { requiredBytes(catalog.getValue(it)) }
        val avail = withContext(io) {
            val probe = if (rootDir.exists()) rootDir else filesDir.apply { mkdirs() }
            availableBytes(probe)
        }
        if (avail < totalNeeded) {
            val deficit = (totalNeeded - avail).coerceAtLeast(1L)
            val neededMb = ceil(deficit / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            b.state.value = PackState.Failed(PackError.NoSpace(neededMb))
            return
        }

        val packTotalBytes = b.ids.sumOf { catalog.getValue(it).approxBytes }
        var completedBytes = b.ids.filter { it !in missing }.sumOf { catalog.getValue(it).approxBytes }
        b.state.value = PackState.Downloading(completedBytes, packTotalBytes)

        try {
            for (id in missing) {
                currentCoroutineContext().ensureActive()
                val spec = catalog.getValue(id)
                val baseBytes = completedBytes
                var failedError: PackError? = null
                locks.getValue(id).withLock {
                    if (!isReadyDir(id, modelDir(id))) {
                        failedError = downloadInternal(
                            id = id,
                            onProgressBytes = { modelBytes ->
                                b.state.value = PackState.Downloading(
                                    bytes = (baseBytes + modelBytes).coerceAtMost(packTotalBytes),
                                    total = packTotalBytes,
                                )
                            },
                        )
                    } else {
                        states.getValue(id).value = ModelState.Ready(modelDir(id))
                    }
                }
                if (failedError != null) {
                    b.state.value = PackState.Failed(failedError!!)
                    return
                }
                if (!isReadyDir(id, modelDir(id))) {
                    b.state.value = PackState.Failed(PackError.DownloadFailed)
                    return
                }
                completedBytes += spec.approxBytes
                b.state.value = PackState.Downloading(completedBytes.coerceAtMost(packTotalBytes), packTotalBytes)
            }
            val allReady = withContext(io) { b.ids.all { isReadyDir(it, modelDir(it)) } }
            b.state.value = if (allReady) PackState.Ready else PackState.Failed(PackError.DownloadFailed)
        } catch (e: CancellationException) {
            b.state.value = computeIdlePackState(b)
            throw e
        }
    }

    private suspend fun downloadInternal(
        id: VoiceModelId,
        onProgressBytes: ((Long) -> Unit)? = null,
    ): PackError? {
        val spec = catalog.getValue(id)
        val state = states.getValue(id)
        val dest = modelDir(id)
        if (isReadyDir(id, dest)) {
            state.value = ModelState.Ready(dest)
            return null
        }

        val required = requiredBytes(spec)
        val avail = withContext(io) {
            val probe = if (rootDir.exists()) rootDir else filesDir.apply { mkdirs() }
            availableBytes(probe)
        }
        if (avail < required) {
            val deficit = (required - avail).coerceAtLeast(1L)
            val neededMb = ceil(deficit / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            state.value = ModelState.Failed("Needs $neededMb MB free", retryable = true)
            return PackError.NoSpace(neededMb)
        }

        val part = partFile(id)
        val tmp = tmpDir(id)
        val cancelToken = CancelToken()
        val listener = object : DownloadListener {
            override fun onProgress(bytes: ULong, total: ULong?) {
                val b = bytes.toLong()
                state.value = ModelState.Downloading(b, total?.toLong() ?: spec.approxBytes)
                onProgressBytes?.invoke(b)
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
            return null
        } catch (e: CancellationException) {
            if (state.value !is ModelState.Ready) {
                state.value = ModelState.Missing
            }
            throw e
        } catch (e: FfiDownloadException.Http) {
            state.value = ModelState.Failed(e.detail, retryable = e.retryable)
            return PackError.DownloadFailed
        } catch (e: FfiDownloadException.Io) {
            state.value = ModelState.Failed(e.detail, retryable = true)
            return classifyIoError(e.detail)
        } catch (_: FfiDownloadException.Cancelled) {
            if (state.value !is ModelState.Ready) {
                state.value = ModelState.Missing
            }
            return PackError.DownloadFailed
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            val msg = e.message ?: "Download failed"
            state.value = ModelState.Failed(msg, retryable = true)
            return classifyIoError(msg)
        } finally {
            if (state.value is ModelState.Downloading || state.value is ModelState.Extracting) {
                state.value = ModelState.Missing
            }
        }
    }

    private fun classifyIoError(detail: String): PackError {
        val lower = detail.lowercase()
        return if (
            "connect" in lower ||
            "network" in lower ||
            "dns" in lower ||
            "host" in lower ||
            "offline" in lower ||
            "unreachable" in lower ||
            "resolve" in lower ||
            "timed out" in lower ||
            "timeout" in lower
        ) {
            PackError.NoConnection
        } else {
            PackError.DownloadFailed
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
        if (!recorded.equals(spec.sha256, ignoreCase = true)) return false
        if (spec.archive && spec.keep.isNotEmpty()) {
            val relPaths = dir.walkTopDown()
                .filter { it.isFile && it.name != VERIFIED_MARKER }
                .map { it.relativeTo(dir).invariantSeparatorsPath }
                .toList()
            if (spec.keep.any { pattern -> relPaths.none { pattern.containsMatchIn(it) } }) {
                return false
            }
        }
        return true
    }

    companion object {
        private const val SPACE_MULTIPLIER = 2.2
        private const val SINGLE_FILE_SPACE_MULTIPLIER = 1.1
        private const val BYTES_PER_MIB = 1024.0 * 1024.0
        private const val VERIFIED_MARKER = ".verified"

        private fun hasLegacyDirs(rootDir: File): Boolean =
            VoiceModels.legacyDirs.any { name -> File(rootDir, name).exists() }

        /** Deletes legacy Whisper and Pocket TTS files under `filesDir/voice/`. Safe to call at startup. */
        fun deleteLegacy(filesDir: File) {
            val rootDir = File(filesDir, "voice")
            if (!rootDir.isDirectory) return
            for (name in VoiceModels.legacyDirs) {
                File(rootDir, name).deleteRecursively()
                File(rootDir, "$name.part").delete()
                File(rootDir, "$name.tmp").deleteRecursively()
            }
        }
    }
}
