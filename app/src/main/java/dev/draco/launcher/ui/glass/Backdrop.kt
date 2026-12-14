package dev.draco.launcher.ui.glass

import android.content.Context
import android.graphics.ImageDecoder
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import dev.chrisbanes.haze.HazeState
import dev.draco.launcher.settings.Theme
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/** The haze source the glass cards blur; null (no blur) outside the home screen. */
val LocalHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * The screen background: black for BLACK; otherwise the chosen photo (GLASS and LIGHT) or the built-in
 * misty gradient. The photo is decoded once per URI, downsampled to the screen size, off the main thread.
 */
@Composable
fun Backdrop(theme: Theme, backgroundUri: String?, modifier: Modifier = Modifier) {
    if (theme == Theme.BLACK) {
        Box(modifier.background(Color.Black))
        return
    }
    val photo = backgroundUri?.let { rememberBackgroundPhoto(it) }
    Box(modifier) {
        if (photo != null) {
            Image(photo, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            // Keeps white text readable on bright photos.
            Box(Modifier.fillMaxSize().background(if (theme == Theme.LIGHT) Color.White.copy(alpha = 0.2f) else Color.Black.copy(alpha = 0.25f)))
        } else if (theme == Theme.LIGHT) {
            MistyGradient(LightStops, vignette = Color(0xFF9AA8AD).copy(alpha = 0.35f))
        } else {
            MistyGradient(GlassStops, vignette = Color.Black.copy(alpha = 0.55f))
        }
    }
}

private val GlassStops = arrayOf(
    0f to Color(0xFF5B6F74),
    0.35f to Color(0xFF3A4B51),
    0.7f to Color(0xFF1A2428),
    1f to Color(0xFF080B0D),
)

private val LightStops = arrayOf(
    0f to Color(0xFFE6ECEE),
    0.5f to Color(0xFFCBD6D9),
    1f to Color(0xFFAEBDC1),
)

/** Teal-grey to near-black with soft out-of-focus lights and a vignette (spec §6A). */
@Composable
private fun MistyGradient(stops: Array<Pair<Float, Color>>, vignette: Color) {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(Brush.verticalGradient(*stops))
        // Soft, warm and cool glows give the blur something to work with.
        glow(Offset(size.width * 0.15f, size.height * 0.62f), size.minDimension * 0.55f, Color(0xFFB59A6A).copy(alpha = 0.16f))
        glow(Offset(size.width * 0.85f, size.height * 0.48f), size.minDimension * 0.5f, Color(0xFF7FA6AE).copy(alpha = 0.18f))
        glow(Offset(size.width * 0.55f, size.height * 0.82f), size.minDimension * 0.45f, Color(0xFFC7A36F).copy(alpha = 0.12f))
        drawRect(
            Brush.radialGradient(
                0.55f to Color.Transparent,
                1f to vignette,
                center = center,
                radius = max(size.width, size.height) * 0.75f,
            ),
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.glow(c: Offset, r: Float, color: Color) {
    drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), center = c, radius = r), radius = r, center = c)
}

/** One decoded photo per process; picking a new one changes the URI and replaces it. */
private object PhotoCache {
    var uri: String? = null
    var bitmap: ImageBitmap? = null
}

@Composable
private fun rememberBackgroundPhoto(uri: String): ImageBitmap? {
    val context = LocalContext.current
    val cached = PhotoCache.bitmap.takeIf { PhotoCache.uri == uri }
    val photo by produceState(cached, uri) {
        if (value != null) return@produceState
        value = withContext(Dispatchers.IO) { decodePhoto(context, uri) }?.also {
            PhotoCache.uri = uri
            PhotoCache.bitmap = it
        }
    }
    return photo
}

private fun decodePhoto(context: Context, uri: String): ImageBitmap? {
    val metrics = context.resources.displayMetrics
    val screenW = metrics.widthPixels
    val screenH = metrics.heightPixels
    return try {
        val source = ImageDecoder.createSource(context.contentResolver, Uri.parse(uri))
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            // Off the Java heap (hardware) and 16-bit where the image is opaque: keeps idle memory low.
            decoder.allocator = ImageDecoder.ALLOCATOR_HARDWARE
            decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
            val w = info.size.width
            val h = info.size.height
            // Scale so the image still covers the screen (crop), never upscale.
            val scale = max(screenW.toFloat() / w, screenH.toFloat() / h)
            if (scale < 1f) decoder.setTargetSize((w * scale).roundToInt().coerceAtLeast(1), (h * scale).roundToInt().coerceAtLeast(1))
        }.asImageBitmap()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null // missing or unreadable file: fall back to the gradient
    }
}

/**
 * Copies a picked image (photo picker URI) into app storage and returns its `file://` URI for
 * `SettingsRepository.setBackgroundUri`. Old backgrounds are deleted. Call off the main thread.
 */
fun importBackground(context: Context, picked: Uri): String? {
    val dir = File(context.filesDir, "backgrounds").apply { mkdirs() }
    val target = File(dir, "bg-${System.currentTimeMillis()}")
    return try {
        context.contentResolver.openInputStream(picked)?.use { input ->
            target.outputStream().use { input.copyTo(it) }
        } ?: return null
        dir.listFiles()?.forEach { if (it != target) it.delete() }
        Uri.fromFile(target).toString()
    } catch (_: Exception) {
        target.delete()
        null
    }
}
