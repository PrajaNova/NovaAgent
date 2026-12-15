package dev.draco.launcher.voice.models

import android.content.Context
import android.os.Build
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** Lifecycle state of a locally cached model. */
sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val bytes: Long, val total: Long) : ModelState
    data object Extracting : ModelState
    data class Ready(val dir: File) : ModelState
    data class Failed(val reason: String, val retryable: Boolean) : ModelState
}

/** Read-only view of model availability and download state for [dev.draco.launcher.voice.VoiceController]. */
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
 * `filesDir/voice/<id>`: tar.bz2 archives are extracted; single-file models are installed as `<id>/<fileName>`.
 */
class ModelManager(
    context: Context,
    private val http: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val catalog: Map<VoiceModelId, VoiceModelSpec> = VoiceModels.byId,
    private val availableBytes: (File) -> Long = { it.usableSpace },
    private val requireHttps: Boolean = !"robolectric".equals(Build.FINGERPRINT, ignoreCase = true),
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
                val parsed = spec.url.toHttpUrlOrNull()
                require(parsed != null && parsed.isHttps) {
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

    /** The installed model file of a single-file (non-archive) model, or null when it isn't ready. */
    suspend fun readyFile(id: VoiceModelId): File? {
        val spec = catalog[id] ?: return null
        require(!spec.archive) { "Model $id is an archive; use ready()" }
        val dir = ready(id) ?: return null
        return File(dir, spec.fileName).takeIf { it.isFile }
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

    /** Stops an in-flight download; the partial file stays, so the next [download] resumes it. */
    suspend fun cancel(id: VoiceModelId) {
        locks.getValue(id).withLock { inFlight[id]?.cancelAndJoin() }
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
                partFile(id).delete()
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

        try {
            fetchWithResume(spec, part, state)
            currentCoroutineContext().ensureActive()

            val actualHash = sha256Hex(part)
            currentCoroutineContext().ensureActive()
            if (!actualHash.equals(spec.sha256, ignoreCase = true)) {
                part.delete()
                tmp.deleteRecursively()
                dest.deleteRecursively()
                state.value = ModelState.Failed("SHA-256 mismatch", retryable = true)
                return
            }

            state.value = ModelState.Extracting
            extractAndInstall(spec, part, tmp, dest)
            state.value = ModelState.Ready(dest)
        } catch (e: CancellationException) {
            if (state.value !is ModelState.Ready) {
                state.value = ModelState.Missing
            }
            throw e
        } catch (e: DownloadException) {
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = e.retryable)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = true)
        } finally {
            if (state.value is ModelState.Downloading || state.value is ModelState.Extracting) {
                state.value = ModelState.Missing
            }
        }
    }

    private suspend fun fetchWithResume(
        spec: VoiceModelSpec,
        part: File,
        state: MutableStateFlow<ModelState>,
    ) {
        rootDir.mkdirs()
        var resumeFrom = if (part.isFile) part.length() else 0L
        for (attempt in 0..1) {
            currentCoroutineContext().ensureActive()
            val req = Request.Builder().url(spec.url).apply {
                if (resumeFrom > 0L) header("Range", "bytes=$resumeFrom-")
            }.build()
            val call = http.newCall(req)
            var responseCompleted = false
            val done = try {
                coroutineScope {
                    val cancelGuard = launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            awaitCancellation()
                        } finally {
                            if (!responseCompleted) call.cancel()
                        }
                    }
                    try {
                        call.execute().use { resp ->
                            if (resp.code == 416 && resumeFrom > 0L && attempt == 0) {
                                part.delete()
                                resumeFrom = 0L
                                responseCompleted = true
                                return@coroutineScope false
                            }
                            if (!resp.isSuccessful) {
                                throw DownloadException(
                                    "HTTP ${resp.code}",
                                    retryable = resp.code >= 500 || resp.code == 429,
                                )
                            }
                            val isPartial = resp.code == 206
                            val range = if (isPartial) parseContentRange(resp.header("Content-Range")) else null
                            if (isPartial && (range == null || range.start != resumeFrom)) {
                                part.delete()
                                if (attempt == 0 && resumeFrom > 0L) {
                                    resumeFrom = 0L
                                    responseCompleted = true
                                    return@coroutineScope false
                                }
                                throw DownloadException(
                                    "Invalid Content-Range: ${resp.header("Content-Range")}",
                                    retryable = true,
                                )
                            }
                            val append = isPartial && resumeFrom > 0L
                            val body = resp.body ?: throw DownloadException("Empty response body", retryable = true)
                            val contentLength = body.contentLength()
                            val total = when {
                                isPartial && range != null -> range.total
                                    ?: if (contentLength > 0L) resumeFrom + contentLength else spec.approxBytes
                                contentLength > 0L -> contentLength
                                else -> spec.approxBytes
                            }
                            var written = if (append) resumeFrom else 0L
                            state.value = ModelState.Downloading(written, total)
                            body.byteStream().use { input ->
                                FileOutputStream(part, append).use { output ->
                                    val buf = ByteArray(BUFFER_SIZE)
                                    while (true) {
                                        currentCoroutineContext().ensureActive()
                                        val n = input.read(buf)
                                        if (n == -1) break
                                        output.write(buf, 0, n)
                                        written += n
                                        state.value = ModelState.Downloading(written, total)
                                    }
                                }
                            }
                            responseCompleted = true
                            true
                        }
                    } finally {
                        cancelGuard.cancel()
                    }
                }
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                throw e
            }
            if (done) return
        }
        throw DownloadException("HTTP 416", retryable = true)
    }

    private suspend fun extractAndInstall(
        spec: VoiceModelSpec,
        part: File,
        tmp: File,
        dest: File,
    ) {
        tmp.deleteRecursively()
        if (!tmp.mkdirs()) throw IOException("Failed to create staging directory")
        try {
            val sourceDir: File
            if (spec.archive) {
                extractTarBz2(part, tmp, spec.keep, maxBytes = spec.approxBytes * MAX_EXTRACT_MULTIPLIER)
                part.delete()
                val children = tmp.listFiles()?.toList().orEmpty()
                sourceDir = if (children.size == 1 && children[0].isDirectory && children[0].name != "espeak-ng-data") {
                    children[0]
                } else {
                    tmp
                }
                if (!hasModelFiles(sourceDir)) {
                    throw IOException("Archive contained no matching model files")
                }
            } else {
                val target = File(tmp, spec.fileName)
                Files.move(part.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                sourceDir = tmp
            }
            File(sourceDir, VERIFIED_MARKER).writeText(spec.sha256.lowercase())
            moveDirAtomically(sourceDir, dest)
        } catch (e: CancellationException) {
            dest.deleteRecursively()
            throw e
        } catch (t: Throwable) {
            part.delete()
            dest.deleteRecursively()
            throw t
        } finally {
            tmp.deleteRecursively()
        }
    }

    private suspend fun extractTarBz2(
        archive: File,
        tmp: File,
        keep: List<Regex>,
        maxBytes: Long,
    ) {
        val tmpPrefix = tmp.canonicalPath + File.separator
        val buf = ByteArray(BUFFER_SIZE)
        var entryCount = 0
        var totalExtracted = 0L
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive)), true).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_TAR_ENTRIES) {
                        throw IOException("Archive exceeds max entry count ($MAX_TAR_ENTRIES)")
                    }
                    val rawName = entry.name
                    if (rawName.startsWith('/') || rawName.startsWith('\\')) {
                        throw IOException("Absolute archive path rejected: $rawName")
                    }
                    var rel = rawName.replace('\\', '/')
                    while (rel.startsWith("./")) {
                        rel = rel.removePrefix("./")
                    }
                    if (rel.split('/').any { it == ".." }) {
                        throw IOException("Unsafe archive path: $rawName")
                    }
                    if (
                        !entry.isFile ||
                        entry.isDirectory ||
                        entry.isSymbolicLink ||
                        entry.isLink ||
                        entry.isFIFO ||
                        entry.isCharacterDevice ||
                        entry.isBlockDevice
                    ) continue
                    if (rel.isEmpty() || keep.none { it.containsMatchIn(rel) }) continue

                    val declaredSize = entry.size
                    if (declaredSize > 0L && totalExtracted + declaredSize > maxBytes) {
                        throw IOException("Archive exceeds max extracted size ($maxBytes bytes)")
                    }

                    val outFile = File(tmp, rel)
                    if (!outFile.canonicalPath.startsWith(tmpPrefix)) {
                        throw IOException("Unsafe archive path: $rel")
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = tar.read(buf)
                            if (n == -1) break
                            totalExtracted += n
                            if (totalExtracted > maxBytes) {
                                throw IOException("Archive exceeds max extracted size ($maxBytes bytes)")
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }

    private fun moveDirAtomically(src: File, dst: File) {
        dst.deleteRecursively()
        try {
            Files.move(
                src.toPath(),
                dst.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (t: Throwable) {
            dst.deleteRecursively()
            throw t
        }
    }

    private suspend fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n == -1) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private data class ContentRange(val start: Long, val end: Long, val total: Long?)

    private fun parseContentRange(header: String?): ContentRange? {
        val match = CONTENT_RANGE_REGEX.matchEntire(header ?: return null) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val totalStr = match.groupValues[3]
        val total = if (totalStr == "*") null else totalStr.toLongOrNull() ?: return null
        if (start > end) return null
        if (total != null && end >= total) return null
        return ContentRange(start, end, total)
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

    private class DownloadException(message: String, val retryable: Boolean) : IOException(message)

    private companion object {
        const val SPACE_MULTIPLIER = 2.2
        const val SINGLE_FILE_SPACE_MULTIPLIER = 1.1
        const val MAX_EXTRACT_MULTIPLIER = 3L
        const val MAX_TAR_ENTRIES = 10_000
        const val BYTES_PER_MIB = 1024.0 * 1024.0
        const val BUFFER_SIZE = 64 * 1024
        const val VERIFIED_MARKER = ".verified"
        val CONTENT_RANGE_REGEX = Regex("""^\s*bytes\s+(\d+)-(\d+)/(\d+|\*)\s*$""", RegexOption.IGNORE_CASE)
    }
}
