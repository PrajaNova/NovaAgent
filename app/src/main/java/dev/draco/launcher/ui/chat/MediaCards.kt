package dev.draco.launcher.ui.chat

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.Settings
import android.webkit.MimeTypeMap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import dev.draco.launcher.agent.acp.ContentBlock
import dev.draco.launcher.ui.glass.GlassIcons
import dev.draco.launcher.ui.glass.PillButton
import dev.draco.launcher.ui.theme.LocalGlass
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

const val FILE_PROVIDER_AUTHORITY = "dev.draco.launcher.files"
const val MAX_IMAGE_BASE64_BYTES = 10 * 1024 * 1024

/** Media attachment rendered inside a streamed agent reply card. */
@Immutable
sealed interface ChatMedia {
    val label: String

    @Immutable
    data class Image(
        val mimeType: String,
        val base64: String,
    ) : ChatMedia {
        override val label: String get() = "Image · $mimeType"
    }

    @Immutable
    data class File(
        val model: FileCardModel,
    ) : ChatMedia {
        override val label: String get() = model.name
    }
}

@Immutable
data class FileCardModel(
    val name: String,
    val sizeLabel: String,
    val mime: String,
    val path: String,
    val agentLabel: String? = null,
)

enum class FileKind { IMAGE, PDF, TEXT, AUDIO, VIDEO, ARCHIVE, OTHER }

enum class FileAvailability { AVAILABLE, NEEDS_PERMISSION, UNAVAILABLE }

sealed interface ImageResult {
    data class Ok(val bitmap: Bitmap) : ImageResult
    data object TooLarge : ImageResult
    data object Invalid : ImageResult
}

/** Converts an ACP [ContentBlock] into a [ChatMedia] card item, or null for text/unknown blocks. */
fun chatMediaOf(block: ContentBlock): ChatMedia? = when (block) {
    is ContentBlock.Image -> ChatMedia.Image(
        mimeType = block.mimeType.ifBlank { "image/png" },
        base64 = block.base64,
    )
    is ContentBlock.ResourceLink, is ContentBlock.Resource -> fileCardOf(block)?.let { ChatMedia.File(it) }
    is ContentBlock.Text, is ContentBlock.Unknown -> null
}

/** Builds a [FileCardModel] for a local [ContentBlock.ResourceLink] or [ContentBlock.Resource]. */
fun fileCardOf(block: ContentBlock): FileCardModel? {
    val (uri, rawName, explicitSize) = when (block) {
        is ContentBlock.ResourceLink -> Triple(block.uri, block.name, block.size)
        is ContentBlock.Resource -> Triple(block.uri, "", null)
        else -> return null
    }
    val path = extractLocalPath(uri) ?: return null
    val canonical = resolveSafeSharedPath(path) ?: return null
    val name = File(canonical).name.ifBlank { canonical.substringAfterLast('/') }.ifBlank { "file" }
    val agentLabel = rawName.trim().takeIf { it.isNotEmpty() && it != name }
    val mime = guessMimeType(name)
    val sizeLabel = explicitSize?.takeIf { it >= 0L }?.let(::formatFileSize).orEmpty()
    return FileCardModel(name = name, sizeLabel = sizeLabel, mime = mime, path = path, agentLabel = agentLabel)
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

/**
 * Decodes a base64 image (or `data:<mime>;base64,…` URI) with bounds-first downsampling.
 * Inputs larger than [MAX_IMAGE_BASE64_BYTES] return [ImageResult.TooLarge] before allocating pixels.
 */
fun decodeImage(base64: String, maxPx: Int = 1600): ImageResult {
    if (maxPx <= 0 || base64.isBlank()) return ImageResult.Invalid
    val payloadStart = if (base64.startsWith("data:", ignoreCase = true)) {
        val comma = base64.indexOf(',')
        if (comma in 0..128 && base64.substring(0, comma).contains(";base64", ignoreCase = true)) {
            comma + 1
        } else {
            return ImageResult.Invalid
        }
    } else {
        0
    }
    val payloadLen = base64.length - payloadStart
    if (payloadLen <= 0) return ImageResult.Invalid
    if (payloadLen > MAX_IMAGE_BASE64_BYTES) return ImageResult.TooLarge

    val bytes = try {
        val slice = if (payloadStart == 0) base64 else base64.substring(payloadStart)
        Base64.getMimeDecoder().decode(slice)
    } catch (_: IllegalArgumentException) {
        return ImageResult.Invalid
    } catch (_: OutOfMemoryError) {
        return ImageResult.TooLarge
    }
    if (bytes.isEmpty()) return ImageResult.Invalid

    return decodeImageBytes(bytes, maxPx)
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

private fun decodeImageBytes(bytes: ByteArray, maxPx: Int): ImageResult = try {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    if (opts.outWidth <= 0 || opts.outHeight <= 0) {
        ImageResult.Invalid
    } else {
        opts.inSampleSize = calculateInSampleSize(opts.outWidth, opts.outHeight, maxPx)
        opts.inJustDecodeBounds = false
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (bmp != null) ImageResult.Ok(bmp) else ImageResult.Invalid
    }
} catch (_: OutOfMemoryError) {
    ImageResult.TooLarge
}

internal fun calculateInSampleSize(width: Int, height: Int, maxPx: Int): Int {
    var sample = 1
    while (width / sample > maxPx || height / sample > maxPx) {
        sample *= 2
    }
    return sample
}

private fun extractLocalPath(rawUri: String): String? {
    val trimmed = rawUri.trim()
    if (trimmed.isEmpty() || '%' in trimmed || hasControlChar(trimmed)) return null
    if (trimmed.startsWith("/")) return trimmed
    if (!trimmed.startsWith("file://", ignoreCase = true)) return null
    val parsed = try {
        val uri = URI(trimmed)
        if (!uri.scheme.equals("file", ignoreCase = true)) return null
        if (!uri.authority.isNullOrEmpty() || !uri.host.isNullOrEmpty()) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        uri.rawPath
    } catch (_: Exception) {
        val afterScheme = trimmed.substring("file://".length)
        if (!afterScheme.startsWith("/") || '?' in afterScheme || '#' in afterScheme) return null
        afterScheme
    }
    return parsed?.takeIf { it.startsWith("/") }
}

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
internal fun resolveSafeSharedPath(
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

internal fun formatFileSize(bytes: Long): String {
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

private fun guessMimeType(name: String): String {
    val dot = name.lastIndexOf('.')
    if (dot < 0 || dot == name.length - 1) return "application/octet-stream"
    val ext = name.substring(dot + 1).lowercase(Locale.US)
    val fromMap = runCatching { MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(ext) }
        .getOrNull()
        ?.takeIf { it.isNotBlank() }
    return fromMap ?: MIME_BY_EXT[ext] ?: "application/octet-stream"
}

internal fun canOpenFile(path: String, mime: String): Boolean {
    val lowerPath = path.trim().lowercase(Locale.US)
    val lowerMime = mime.trim().lowercase(Locale.US)
    return !lowerPath.endsWith(".apk") && lowerMime != APK_MIME
}

internal fun resolveFileProviderUri(context: Context, path: String): Uri? {
    val canonical = resolveSafeSharedPath(path) ?: return null
    return runCatching {
        FileProvider.getUriForFile(context, FILE_PROVIDER_AUTHORITY, File(canonical))
    }.getOrNull()
}

internal fun openFileIntent(context: Context, path: String, mime: String): Intent? {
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

internal fun shareFileIntent(context: Context, path: String, mime: String, title: String): Intent? {
    val uri = resolveFileProviderUri(context, path) ?: return null
    return shareUriChooser(context, uri, mime, title)
}

private fun shareUriChooser(context: Context, uri: Uri, mime: String, title: String): Intent {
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

@Immutable
private data class ViewerImage(
    val bitmap: Bitmap,
    val mimeType: String,
    val title: String,
)

/** Renders all [ChatMedia] cards for an agent reply and hosts the full-screen image viewer. */
@Composable
fun MediaCardsList(items: List<ChatMedia>, modifier: Modifier = Modifier) {
    var viewer by remember { mutableStateOf<ViewerImage?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        for (item in items) {
            when (item) {
                is ChatMedia.Image -> ImageMediaCard(item = item, onOpenViewer = { viewer = it })
                is ChatMedia.File -> FileMediaCard(model = item.model, onOpenViewer = { viewer = it })
            }
        }
    }

    viewer?.let { img ->
        FullScreenImageViewer(image = img, onDismiss = { viewer = null })
    }
}

@Composable
private fun ImageMediaCard(
    item: ChatMedia.Image,
    onOpenViewer: (ViewerImage) -> Unit,
) {
    val g = LocalGlass.current
    val shape = RoundedCornerShape(16.dp)
    val result by produceState<ImageResult?>(initialValue = null, item.base64) {
        value = withContext(Dispatchers.IO) { decodeImage(item.base64) }
    }

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(g.circle)
            .border(1.dp, g.circleBorder, shape)
            .let { mod ->
                val ok = result as? ImageResult.Ok
                if (ok != null) {
                    mod.clickable(role = Role.Image) {
                        onOpenViewer(ViewerImage(ok.bitmap, item.mimeType, item.label))
                    }
                } else {
                    mod
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        when (val r = result) {
            null -> Row(
                Modifier.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = g.accent)
                Spacer(Modifier.width(10.dp))
                Text("Loading image…", color = g.fgMuted, fontSize = 13.sp)
            }
            is ImageResult.TooLarge -> Text(
                "Image too large",
                color = g.fgMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(14.dp),
            )
            is ImageResult.Invalid -> Text(
                "Image unavailable",
                color = g.fgMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(14.dp),
            )
            is ImageResult.Ok -> Image(
                bitmap = r.bitmap.asImageBitmap(),
                contentDescription = item.label,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 260.dp)
                    .padding(6.dp)
                    .clip(RoundedCornerShape(12.dp)),
            )
        }
    }
}

private data class FileProbe(
    val availability: FileAvailability,
    val sizeLabel: String,
)

private fun probeFile(path: String, needSize: Boolean): FileProbe {
    val availability = checkFileAvailability(path)
    val sizeLabel = if (needSize && availability == FileAvailability.AVAILABLE) {
        resolveSafeSharedPath(path)
            ?.let(::File)
            ?.takeIf { it.exists() && it.isFile }
            ?.let { formatFileSize(it.length()) }
            .orEmpty()
    } else {
        ""
    }
    return FileProbe(availability = availability, sizeLabel = sizeLabel)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FileMediaCard(
    model: FileCardModel,
    onOpenViewer: (ViewerImage) -> Unit,
) {
    val g = LocalGlass.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) resumeTick++
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val probe by produceState<FileProbe?>(initialValue = null, model.path, model.sizeLabel, resumeTick) {
        value = withContext(Dispatchers.IO) { probeFile(model.path, needSize = model.sizeLabel.isBlank()) }
    }
    val availability = probe?.availability
    val effectiveSize = model.sizeLabel.ifBlank { probe?.sizeLabel.orEmpty() }
    val kind = remember(model.mime) { fileKindOf(model.mime) }
    val preview by produceState<ImageResult?>(initialValue = null, model.path, availability) {
        value = if (kind == FileKind.IMAGE && availability == FileAvailability.AVAILABLE) {
            withContext(Dispatchers.IO) { decodeImageFile(model.path) }
        } else {
            null
        }
    }

    val shape = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(g.circle)
            .border(1.dp, g.circleBorder, shape)
            .padding(12.dp),
    ) {
        if (preview is ImageResult.Ok) {
            val bmp = (preview as ImageResult.Ok).bitmap
            Image(
                bitmap = bmp.asImageBitmap(),
                contentDescription = model.name,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(role = Role.Image) {
                        onOpenViewer(ViewerImage(bmp, model.mime, model.name))
                    },
            )
            Spacer(Modifier.height(10.dp))
        } else if (preview is ImageResult.TooLarge) {
            Text("Image too large", color = g.fgMuted, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(g.circle)
                    .border(1.dp, g.circleBorder, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = fileIconFor(kind),
                    contentDescription = null,
                    tint = g.accent,
                    modifier = Modifier.size(20.dp),
                )
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    text = model.name,
                    color = g.fg,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!model.agentLabel.isNullOrBlank()) {
                    Text(
                        text = model.agentLabel,
                        color = g.fgMuted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                val subtitle = listOfNotNull(
                    effectiveSize.takeIf { it.isNotBlank() },
                    shortTypeLabel(kind, model.mime),
                ).joinToString(" · ")
                if (subtitle.isNotEmpty()) {
                    Text(
                        text = subtitle,
                        color = g.fgMuted,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(10.dp))
        when (availability) {
            null -> Text("Checking file…", color = g.fgMuted, fontSize = 12.sp)
            FileAvailability.AVAILABLE -> {
                val allowOpen = remember(model.path, model.mime) { canOpenFile(model.path, model.mime) }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (allowOpen) {
                        PillButton(
                            text = "Open",
                            onClick = {
                                scope.launch {
                                    withContext(Dispatchers.IO) { openFileIntent(context, model.path, model.mime) }
                                        ?.let(context::tryStart)
                                }
                            },
                            primary = true,
                        )
                    }
                    PillButton(
                        text = "Share",
                        onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { shareFileIntent(context, model.path, model.mime, model.name) }
                                    ?.let(context::tryStart)
                            }
                        },
                        primary = !allowOpen,
                    )
                }
            }
            FileAvailability.NEEDS_PERMISSION -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "All-files access is needed to open or share files.",
                    color = g.fgMuted,
                    fontSize = 12.sp,
                )
                PillButton(
                    text = "Grant file access",
                    onClick = { openManageAllFiles(context) },
                    primary = true,
                )
            }
            FileAvailability.UNAVAILABLE -> Text(
                "File not available",
                color = g.fgMuted,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
private fun FullScreenImageViewer(
    image: ViewerImage,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var scale by remember(image) { mutableFloatStateOf(1f) }
    var offset by remember(image) { mutableStateOf(Offset.Zero) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.94f))
                .systemBarsPadding(),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .onSizeChanged { containerSize = it }
                    .pointerInput(image) {
                        detectTapGestures(
                            onDoubleTap = {
                                if (scale > 1.05f) {
                                    scale = 1f
                                    offset = Offset.Zero
                                } else {
                                    scale = 2.5f
                                }
                            },
                        )
                    }
                    .pointerInput(image) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            val nextScale = (scale * zoom).coerceIn(1f, 5f)
                            scale = nextScale
                            if (nextScale <= 1f) {
                                offset = Offset.Zero
                            } else {
                                val maxX = (containerSize.width * (nextScale - 1f)) / 2f
                                val maxY = (containerSize.height * (nextScale - 1f)) / 2f
                                offset = Offset(
                                    x = (offset.x + pan.x).coerceIn(-maxX, maxX),
                                    y = (offset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = image.bitmap.asImageBitmap(),
                    contentDescription = image.title,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer(
                            scaleX = scale,
                            scaleY = scale,
                            translationX = offset.x,
                            translationY = offset.y,
                        ),
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                        .clickable(role = Role.Button, onClickLabel = "Close", onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(GlassIcons.Close, contentDescription = "Close", tint = Color.White, modifier = Modifier.size(18.dp))
                }

                PillButton(
                    text = "Share",
                    onClick = { scope.launch { shareBitmap(context, image.bitmap, image.mimeType, image.title) } },
                    primary = true,
                )
            }
        }
    }
}

private fun shortTypeLabel(kind: FileKind, mime: String): String = when (kind) {
    FileKind.IMAGE -> "Image"
    FileKind.PDF -> "PDF"
    FileKind.TEXT -> "Text"
    FileKind.AUDIO -> "Audio"
    FileKind.VIDEO -> "Video"
    FileKind.ARCHIVE -> "Archive"
    FileKind.OTHER -> mime.substringAfter('/').uppercase(Locale.US).take(12).ifBlank { "File" }
}

private fun fileIconFor(kind: FileKind): ImageVector = when (kind) {
    FileKind.IMAGE -> MediaIcons.Image
    FileKind.PDF -> MediaIcons.Pdf
    FileKind.TEXT -> MediaIcons.Document
    FileKind.AUDIO -> MediaIcons.Audio
    FileKind.VIDEO -> MediaIcons.Video
    FileKind.ARCHIVE -> MediaIcons.Archive
    FileKind.OTHER -> MediaIcons.File
}

/** Material vector paths (Apache 2.0), matching [GlassIcons]. */
private object MediaIcons {
    val File: ImageVector = vector(
        "M14,2H6C4.9,2 4,2.9 4,4v16c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V8l-6,-6zm4,18H6V4h7v5h5v11z",
    )
    val Document: ImageVector = vector(
        "M14,2H6C4.9,2 4,2.9 4,4v16c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V8l-6,-6zm2,16H8v-2h8v2zm0,-4H8v-2h8v2zm-3,-5V3.5L18.5,9H13z",
    )
    val Pdf: ImageVector = vector(
        "M20,2H8C6.9,2 6,2.9 6,4v12c0,1.1 0.9,2 2,2h12c1.1,0 2,-0.9 2,-2V4c0,-1.1 -0.9,-2 -2,-2zm0,14H8V4h12v12zM4,6H2v14c0,1.1 0.9,2 2,2h14v-2H4V6zm12,6V9c0,-0.55 -0.45,-1 -1,-1h-2v5h2c0.55,0 1,-0.45 1,-1zm-2,-3h1v3h-1V9z",
    )
    val Image: ImageVector = vector(
        "M21,19V5c0,-1.1 -0.9,-2 -2,-2H5c-1.1,0 -2,0.9 -2,2v14c0,1.1 0.9,2 2,2h14c1.1,0 2,-0.9 2,-2zM8.5,13.5l2.5,3.01L14.5,12l4.5,6H5l3.5,-4.5z",
    )
    val Audio: ImageVector = vector(
        "M12,3v10.55c-0.59,-0.34 -1.27,-0.55 -2,-0.55 -2.21,0 -4,1.79 -4,4s1.79,4 4,4 4,-1.79 4,-4V7h4V3h-6z",
    )
    val Video: ImageVector = vector(
        "M17,10.5V7c0,-0.55 -0.45,-1 -1,-1H4c-0.55,0 -1,0.45 -1,1v10c0,0.55 0.45,1 1,1h12c0.55,0 1,-0.45 1,-1v-3.5l4,4v-11l-4,4z",
    )
    val Archive: ImageVector = vector(
        "M20,6h-8l-2,-2H4C2.9,4 2,4.9 2,6v12c0,1.1 0.9,2 2,2h16c1.1,0 2,-0.9 2,-2V8c0,-1.1 -0.9,-2 -2,-2zm-4,10h-2v-2h2v2zm0,-4h-2v-2h2v2zm-2,-4h2v2h-2V8z",
    )

    private fun vector(path: String): ImageVector =
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(pathData = addPathNodes(path), fill = SolidColor(Color.White))
            .build()
}

private const val SDCARD_PREFIX = "/sdcard/"
private const val EMULATED_ROOT_PREFIX = "/storage/emulated/0/"
private const val APK_MIME = "application/vnd.android.package-archive"
private const val SHARED_IMAGE_MAX_AGE_MS = 60 * 60_000L
private val ANDROID_SDCARD_FILE = File("/sdcard")
private val ANDROID_EMULATED_ROOT_FILE = File("/storage/emulated/0")

private val TEXT_PATH_REGEX = Regex(
    """(?:^|(?<=[\s"'`(\[{<,;:])|(?<=file://))((?:/sdcard|/storage/emulated/0)/[^\s"'`<>()\[\]{}*]+)""",
)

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
