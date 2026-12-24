package com.prajanova.agent.platform.attach

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

const val FILE_PROVIDER_AUTHORITY = "com.prajanova.agent.files"

internal const val SDCARD_PREFIX = "/sdcard/"
internal const val EMULATED_ROOT_PREFIX = "/storage/emulated/0/"
private const val APK_MIME = "application/vnd.android.package-archive"
private val ANDROID_SDCARD_FILE = File("/sdcard")
private val ANDROID_EMULATED_ROOT_FILE = File("/storage/emulated/0")

private fun defaultCanonicalPath(file: File): String? =
    runCatching { file.canonicalPath }.getOrNull()

private fun defaultExternalRoot(): File? = try {
    Environment.getExternalStorageDirectory()
} catch (_: RuntimeException) {
    null
}

/**
 * Single strict path gate used across card creation, text extraction, availability/size probing,
 * image decoding, and FileProvider intent construction.
 *
 * Accepts only absolute paths with no dot-prefixed segments, `..`, `%`-encoding, or control
 * characters whose canonical path stays strictly inside the canonical external storage root.
 */
fun resolveSafeSharedPath(
    path: String,
    externalRoot: File? = defaultExternalRoot(),
    canonicalize: (File) -> String? = ::defaultCanonicalPath,
): String? {
    if (!isCleanAbsolutePath(path)) return null
    val canonical = canonicalize(File(path)) ?: return null
    if ('%' in canonical || hasControlChar(canonical)) return null

    val canonicalRoot = externalRoot?.let(canonicalize)?.trimEnd('/')
    if (!canonicalRoot.isNullOrEmpty() && canonicalRoot.startsWith("/") && canonicalRoot.length > 1) {
        if (canonical.startsWith("$canonicalRoot/")) {
            val rel = canonical.removePrefix("$canonicalRoot/")
            if (isCleanRelativeSegments(rel)) return canonical
        }
    }

    // Host JVM / Robolectric tests run off-device where /storage/emulated/0 and /sdcard do not exist.
    if (!ANDROID_EMULATED_ROOT_FILE.exists() && !ANDROID_SDCARD_FILE.exists()) {
        val rel = when {
            canonical.startsWith(EMULATED_ROOT_PREFIX) -> canonical.removePrefix(EMULATED_ROOT_PREFIX)
            canonical.startsWith(SDCARD_PREFIX) -> canonical.removePrefix(SDCARD_PREFIX)
            else -> null
        }
        if (rel != null && isCleanRelativeSegments(rel)) return canonical
    }
    return null
}

private fun isCleanAbsolutePath(path: String): Boolean {
    if (path.isEmpty() || !path.startsWith("/") || path.endsWith("/")) return false
    if ('%' in path || hasControlChar(path)) return false
    return isCleanRelativeSegments(path.removePrefix("/"))
}

private fun isCleanRelativeSegments(rel: String): Boolean {
    if (rel.isEmpty() || rel.endsWith("/")) return false
    for (seg in rel.split('/')) {
        if (seg.isEmpty() || seg == "." || seg == ".." || seg.startsWith('.')) return false
    }
    return true
}

private fun hasControlChar(value: String): Boolean =
    value.any { it.code < 0x20 || it.code == 0x7F }

fun formatFileSize(bytes: Long): String {
    if (bytes < 1024L) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return formatUnit(kb, "KB")
    val mb = kb / 1024.0
    if (mb < 1024.0) return formatUnit(mb, "MB")
    return formatUnit(mb / 1024.0, "GB")
}

private fun formatUnit(value: Double, unit: String): String {
    val formatted = String.format(Locale.US, "%.1f", value).removeSuffix(".0")
    return "$formatted $unit"
}

fun guessMimeType(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot < 0 || dot == name.length - 1) return "application/octet-stream"
    val ext = name.substring(dot + 1).lowercase(Locale.US)
    val fromMap = runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
    return fromMap ?: MIME_BY_EXT[ext] ?: "application/octet-stream"
}

fun canOpenFile(path: String, mime: String): Boolean {
    val lowerPath = path.trim().lowercase(Locale.US)
    val lowerMime = mime.trim().lowercase(Locale.US)
    return !lowerPath.endsWith(".apk") && lowerMime != APK_MIME
}

fun resolveFileProviderUri(context: Context, path: String): Uri? {
    val canonical = resolveSafeSharedPath(path) ?: return null
    return runCatching {
        FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, File(canonical))
    }.getOrNull()
}

fun openFileIntent(context: Context, path: String, mime: String): Intent? {
    val canonical = resolveSafeSharedPath(path) ?: return null
    if (!canOpenFile(canonical, mime)) return null
    val uri = runCatching {
        FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, File(canonical))
    }.getOrNull() ?: return null
    return Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, mime.ifBlank { "*/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

fun shareFileIntent(context: Context, path: String, mime: String, title: String): Intent? {
    val uri = resolveFileProviderUri(context, path) ?: return null
    return shareUriChooser(context, uri, mime, title)
}

internal fun shareUriChooser(context: Context, uri: Uri, mime: String, title: String): Intent {
    val send = Intent(Intent.ACTION_SEND).apply {
        type = mime.ifBlank { "*/*" }
        putExtra(Intent.EXTRA_STREAM, uri)
        clipData = ClipData.newUri(context.contentResolver, title, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    return Intent.createChooser(send, title).apply {
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

private val MIME_BY_EXT = mapOf(
    "png" to "image/png",
    "jpg" to "image/jpeg",
    "jpeg" to "image/jpeg",
    "webp" to "image/webp",
    "gif" to "image/gif",
    "bmp" to "image/bmp",
    "heic" to "image/heic",
    "svg" to "image/svg+xml",
    "pdf" to "application/pdf",
    "txt" to "text/plain",
    "md" to "text/markdown",
    "log" to "text/plain",
    "csv" to "text/csv",
    "json" to "application/json",
    "xml" to "application/xml",
    "html" to "text/html",
    "kt" to "text/plain",
    "py" to "text/plain",
    "sh" to "text/plain",
    "mp3" to "audio/mpeg",
    "wav" to "audio/wav",
    "m4a" to "audio/mp4",
    "ogg" to "audio/ogg",
    "flac" to "audio/flac",
    "mp4" to "video/mp4",
    "mkv" to "video/x-matroska",
    "webm" to "video/webm",
    "mov" to "video/quicktime",
    "zip" to "application/zip",
    "tar" to "application/x-tar",
    "gz" to "application/gzip",
    "7z" to "application/x-7z-compressed",
    "apk" to "application/vnd.android.package-archive",
)
