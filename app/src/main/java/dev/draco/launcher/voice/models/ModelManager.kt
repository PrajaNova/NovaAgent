package dev.draco.launcher.voice.models

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.ceil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream

/** Lifecycle state of a locally cached voice model. */
sealed interface ModelState {
    data object Missing : ModelState
    data class Downloading(val bytes: Long, val total: Long) : ModelState
    data object Extracting : ModelState
    data class Ready(val dir: File) : ModelState
    data class Failed(val reason: String, val retryable: Boolean) : ModelState
}

/**
 * Downloads, verifies (SHA-256), and extracts on-device voice models into `filesDir/voice/<id>`.
 */
class ModelManager(
    context: Context,
    private val http: OkHttpClient,
    private val io: CoroutineDispatcher,
    private val catalog: Map<VoiceModelId, VoiceModelSpec> = VoiceModels.byId,
    private val availableBytes: (File) -> Long = { it.usableSpace },
) {
    private val filesDir: File = context.applicationContext.filesDir
    private val rootDir: File = File(filesDir, "voice")

    private val states: Map<VoiceModelId, MutableStateFlow<ModelState>> = VoiceModelId.entries.associateWith { id ->
        val dir = modelDir(id)
        val initial = if (isPopulatedDir(dir)) ModelState.Ready(dir) else ModelState.Missing
        MutableStateFlow(initial)
    }

    private val inFlight = ConcurrentHashMap<VoiceModelId, Deferred<Unit>>()

    fun state(id: VoiceModelId): StateFlow<ModelState> = states.getValue(id).asStateFlow()

    fun ready(id: VoiceModelId): File? =
        (states.getValue(id).value as? ModelState.Ready)?.dir?.takeIf(::isPopulatedDir)

    fun freeSpaceOk(id: VoiceModelId): Boolean {
        val spec = catalog.getValue(id)
        val probe = if (rootDir.exists()) rootDir else filesDir.apply { mkdirs() }
        return availableBytes(probe) >= requiredBytes(spec)
    }

    suspend fun download(id: VoiceModelId) {
        if (ready(id) != null) return

        var owner = false
        val deferred = inFlight.computeIfAbsent(id) {
            owner = true
            CompletableDeferred()
        }
        if (!owner) {
            deferred.await()
            return
        }

        val mine = deferred as CompletableDeferred<Unit>
        try {
            withContext(io) { downloadInternal(id) }
            mine.complete(Unit)
        } catch (t: Throwable) {
            mine.completeExceptionally(t)
            if (t is CancellationException) throw t
        } finally {
            inFlight.remove(id, mine)
        }
    }

    suspend fun downloadDefaults() {
        for (id in VoiceModels.defaults) {
            download(id)
        }
    }

    fun delete(id: VoiceModelId) {
        inFlight.remove(id)?.cancel()
        modelDir(id).deleteRecursively()
        partFile(id).delete()
        tmpDir(id).deleteRecursively()
        states.getValue(id).value = ModelState.Missing
    }

    private suspend fun downloadInternal(id: VoiceModelId) {
        if (ready(id) != null) return
        val spec = catalog.getValue(id)
        val state = states.getValue(id)

        if (!freeSpaceOk(id)) {
            val neededMb = ceil(requiredBytes(spec) / BYTES_PER_MIB).toLong().coerceAtLeast(1L)
            state.value = ModelState.Failed("Needs $neededMb MB free", retryable = true)
            return
        }

        val part = partFile(id)
        val tmp = tmpDir(id)
        val dest = modelDir(id)

        try {
            fetchWithResume(spec, part, state)
            currentCoroutineContext().ensureActive()

            val actualHash = sha256Hex(part)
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
            throw e
        } catch (e: DownloadException) {
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = e.retryable)
        } catch (e: Exception) {
            state.value = ModelState.Failed(e.message ?: "Download failed", retryable = true)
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
            val req = Request.Builder().url(spec.url).apply {
                if (resumeFrom > 0L) header("Range", "bytes=$resumeFrom-")
            }.build()
            val call = http.newCall(req)
            val handle = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
            try {
                call.execute().use { resp ->
                    if (resp.code == 416 && resumeFrom > 0L && attempt == 0) {
                        part.delete()
                        resumeFrom = 0L
                        return@use
                    }
                    if (!resp.isSuccessful) {
                        throw DownloadException(
                            "HTTP ${resp.code}",
                            retryable = resp.code >= 500 || resp.code == 429,
                        )
                    }
                    val append = resp.code == 206 && resumeFrom > 0L
                    val body = resp.body ?: throw DownloadException("Empty response body", retryable = true)
                    val contentLength = body.contentLength()
                    val total = when {
                        append -> parseContentRangeTotal(resp.header("Content-Range"))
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
                    return
                }
            } finally {
                handle?.dispose()
            }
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
                extractTarBz2(part, tmp, spec.keep)
                part.delete()
                val children = tmp.listFiles()?.toList().orEmpty()
                sourceDir = if (children.size == 1 && children[0].isDirectory && children[0].name != "espeak-ng-data") {
                    children[0]
                } else {
                    tmp
                }
                if (!isPopulatedDir(sourceDir)) {
                    throw IOException("Archive contained no matching model files")
                }
            } else {
                val fileName = spec.url.substringAfterLast('/').substringBefore('?').ifEmpty { "model.onnx" }
                val target = File(tmp, fileName)
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                sourceDir = tmp
            }
            dest.deleteRecursively()
            moveDir(sourceDir, dest)
        } finally {
            tmp.deleteRecursively()
        }
    }

    private suspend fun extractTarBz2(archive: File, tmp: File, keep: List<Regex>) {
        val tmpPrefix = tmp.canonicalPath + File.separator
        val buf = ByteArray(BUFFER_SIZE)
        BZip2CompressorInputStream(BufferedInputStream(FileInputStream(archive)), true).use { bz ->
            TarArchiveInputStream(bz).use { tar ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val entry = tar.nextEntry ?: break
                    if (!entry.isFile) continue
                    val rel = entry.name.replace('\\', '/').trimStart('/').removePrefix("./")
                    if (rel.isEmpty() || rel.split('/').any { it == ".." }) continue
                    if (keep.isNotEmpty() && keep.none { it.containsMatchIn(rel) }) continue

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
                            output.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }

    private fun moveDir(src: File, dst: File) {
        try {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } catch (_: IOException) {
            if (!src.renameTo(dst)) {
                src.copyRecursively(dst, overwrite = true)
            }
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        FileInputStream(file).use { input ->
            while (true) {
                val n = input.read(buf)
                if (n == -1) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun parseContentRangeTotal(header: String?): Long? {
        val total = header?.substringAfter('/', "")?.trim() ?: return null
        return if (total == "*") null else total.toLongOrNull()
    }

    private fun requiredBytes(spec: VoiceModelSpec): Long = ceil(spec.approxBytes * SPACE_MULTIPLIER).toLong()

    private fun modelDir(id: VoiceModelId): File = File(rootDir, id.name.lowercase())

    private fun partFile(id: VoiceModelId): File = File(rootDir, "${id.name.lowercase()}.part")

    private fun tmpDir(id: VoiceModelId): File = File(rootDir, "${id.name.lowercase()}.tmp")

    private fun isPopulatedDir(dir: File): Boolean =
        dir.isDirectory && (dir.listFiles()?.isNotEmpty() == true)

    private class DownloadException(message: String, val retryable: Boolean) : IOException(message)

    private companion object {
        const val SPACE_MULTIPLIER = 2.2
        const val BYTES_PER_MIB = 1024.0 * 1024.0
        const val BUFFER_SIZE = 64 * 1024
    }
}
