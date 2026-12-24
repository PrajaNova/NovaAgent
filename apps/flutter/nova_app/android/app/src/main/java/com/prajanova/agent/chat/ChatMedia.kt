package com.prajanova.agent.chat

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import androidx.core.content.FileProvider
import com.prajanova.agent.platform.attach.EMULATED_ROOT_PREFIX
import com.prajanova.agent.platform.attach.FILE_PROVIDER_AUTHORITY
import com.prajanova.agent.platform.attach.SDCARD_PREFIX
import com.prajanova.agent.platform.attach.guessMimeType
import com.prajanova.agent.platform.attach.resolveSafeSharedPath
import com.prajanova.agent.platform.attach.shareUriChooser
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

sealed interface ChatMedia {
    val label: String

        data class File(
        val model: FileCardModel,
    ) : ChatMedia {
        override val label: String get() = model.name
    }
}

data class FileCardModel(
    val name: String,
    val sizeLabel: String,
    val mime: String,
    val path: String,
)

enum class FileKind { IMAGE, PDF, TEXT, AUDIO, VIDEO, ARCHIVE, OTHER }

enum class FileAvailability { AVAILABLE, NEEDS_PERMISSION, UNAVAILABLE }

sealed interface ImageResult {
    data class Ok(val bitmap: Bitmap) : ImageResult
    data object TooLarge : ImageResult
    data object Invalid : ImageResult
}

/** Extracts unique local `/sdcard/…` and `/storage/emulated/0/…` file cards mentioned in [text]. */
fun extractFileCardsFromText(text: String): List<FileCardModel> {
    if (text.isEmpty()) return emptyList()
    val seen = HashSet<String>()
    val result = ArrayList<FileCardModel>()
    for (match in TEXT_PATH_REGEX.findAll(text)) {
        val candidate = match.groupValues[1].trimEnd('.', ',', ';', ':', '!', '?', '~')
        val canonical = resolveSafeSharedPath(candidate) ?: continue
        val key = normalizedPathKey(candidate)
        if (!seen.add(key)) continue
        val name = File(canonical).name.ifBlank { canonical.substringAfterLast('/') }.ifBlank { "file" }
        val mime = guessMimeType(name)
        result += FileCardModel(
            name = name,
            sizeLabel = "",
            mime = mime,
            path = candidate,
        )
    }
    return result
}

internal fun normalizedPathKey(path: String): String =
    if (path.startsWith(EMULATED_ROOT_PREFIX)) {
        SDCARD_PREFIX + path.removePrefix(EMULATED_ROOT_PREFIX)
    } else {
        path
    }

fun fileKindOf(mime: String): FileKind {
    val lower = mime.lowercase(Locale.US)
    return when {
        lower.startsWith("image/") -> FileKind.IMAGE
        lower == "application/pdf" -> FileKind.PDF
        lower.startsWith("text/") ||
            lower == "application/json" ||
            lower == "application/xml" -> FileKind.TEXT
        lower.startsWith("audio/") -> FileKind.AUDIO
        lower.startsWith("video/") -> FileKind.VIDEO
        lower == "application/zip" ||
            lower == "application/x-tar" ||
            lower == "application/gzip" ||
            lower == "application/x-7z-compressed" ||
            lower == "application/vnd.android.package-archive" -> FileKind.ARCHIVE
        else -> FileKind.OTHER
    }
}

fun checkFileAvailability(
    path: String,
    // minSdk is 31 (Android 12); Environment.isExternalStorageManager() (API 30+) needs no version guard.
    hasAllFilesAccess: Boolean = Environment.isExternalStorageManager(),
): FileAvailability {
    val canonical = resolveSafeSharedPath(path) ?: return FileAvailability.UNAVAILABLE
    val file = File(canonical)
    if (file.exists() && file.isFile && file.canRead()) return FileAvailability.AVAILABLE
    return if (!hasAllFilesAccess) FileAvailability.NEEDS_PERMISSION else FileAvailability.UNAVAILABLE
}

/** Decodes a local image file with bounds-first downsampling. */
fun decodeImageFile(path: String, maxPx: Int = 1600): ImageResult {
    if (maxPx <= 0) return ImageResult.Invalid
    val canonical = resolveSafeSharedPath(path) ?: return ImageResult.Invalid
    val file = File(canonical)
    if (!file.exists() || !file.isFile || !file.canRead()) return ImageResult.Invalid
    return try {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return ImageResult.Invalid
        opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxPx)
        opts.inJustDecodeBounds = false
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return ImageResult.Invalid
        ImageResult.Ok(bmp)
    } catch (_: OutOfMemoryError) {
        ImageResult.TooLarge
    } catch (_: Exception) {
        ImageResult.Invalid
    }
}

internal fun calculateInSampleSize(width: Int, height: Int, maxPx: Int): Int {
    var sample = 1
    while (width / sample > maxPx || height / sample > maxPx) {
        sample *= 2
    }
    return sample
}

internal fun manageAllFilesIntent(packageName: String): Intent =
    Intent(
        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
        Uri.parse("package:$packageName"),
    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

internal fun openManageAllFiles(context: Context) {
    if (context.tryStart(manageAllFilesIntent(context.packageName))) return
    context.tryStart(
        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

internal suspend fun shareBitmap(
    context: Context,
    bitmap: Bitmap,
    mimeType: String,
    title: String,
    uriForFile: (File) -> Uri = { FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, it) },
) {
    val (format, ext, mime) = when {
        mimeType.equals("image/jpeg", ignoreCase = true) || mimeType.equals("image/jpg", ignoreCase = true) ->
            Triple(Bitmap.CompressFormat.JPEG, "jpg", "image/jpeg")
        else -> Triple(Bitmap.CompressFormat.PNG, "png", "image/png")
    }
    val uri = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "shared_images").apply { mkdirs() }
        val target = File.createTempFile("share-", ".$ext", dir)
        runCatching {
            target.outputStream().use { out -> bitmap.compress(format, 95, out) }
            pruneSharedImages(dir, keep = target)
            uriForFile(target)
        }.getOrNull()
    } ?: return
    context.tryStart(shareUriChooser(context, uri, mime, title))
}

internal fun pruneSharedImages(
    dir: File,
    keep: File? = null,
    nowMs: Long = System.currentTimeMillis(),
    maxAgeMs: Long = SHARED_IMAGE_MAX_AGE_MS,
) {
    val cutoff = nowMs - maxAgeMs
    dir.listFiles()?.forEach { file ->
        if (file != keep && file.isFile && file.lastModified() < cutoff) file.delete()
    }
}

private fun Context.tryStart(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}

internal const val SHARED_IMAGE_MAX_AGE_MS = 60 * 60_000L

private val TEXT_PATH_REGEX = Regex(
    """(?:^|(?<=[\s"'`(\[{<,;:])|(?<=file://))((?:/sdcard|/storage/emulated/0)/[^\s"'`<>()\[\]{}*]+)""",
)

/** Only http(s) links in replies may be opened. */
internal fun isSafeHttpUrl(url: String): Boolean {
    val trimmed = url.trim()
    return trimmed.startsWith("http://", ignoreCase = true) ||
        trimmed.startsWith("https://", ignoreCase = true)
}
