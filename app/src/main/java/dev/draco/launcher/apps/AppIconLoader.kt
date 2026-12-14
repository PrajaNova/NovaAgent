package dev.draco.launcher.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.AdaptiveIconDrawable
import android.os.Build
import android.os.UserManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Loads Android 13+ themed (monochrome) app icons, drawn white at 48 dp, off the main thread.
 * Bitmaps are ALPHA_8 (the glyph's shape only), so the UI tints them with the theme colour and each costs a
 * quarter of an ARGB bitmap. Apps without a monochrome layer get null; the UI shows the first letter.
 */
class AppIconLoader(
    context: Context,
    private val cache: LruCache<String, Slot> = LruCache(200),
) {
    /** A cached result; [bitmap] is null when the app has no monochrome icon. */
    class Slot(val bitmap: ImageBitmap?)

    private val ctx = context.applicationContext
    private val launcherApps by lazy { ctx.getSystemService(LauncherApps::class.java) }
    private val userManager by lazy { ctx.getSystemService(UserManager::class.java) }

    /** The cached icon, without loading; lets the UI draw a known icon on its first frame. */
    fun peek(app: AppEntry): ImageBitmap? = cache.get(app.id)?.bitmap

    suspend fun icon(app: AppEntry): ImageBitmap? {
        cache.get(app.id)?.let { return it.bitmap }
        return withContext(Dispatchers.Default) {
            try {
                render(app).also { cache.put(app.id, Slot(it)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: RuntimeException) {
                null // e.g. a locked profile; not cached so a later call can retry
            }
        }
    }

    /** Drops cached icons, e.g. after apps are updated. */
    fun clear() = cache.evictAll()

    private fun render(app: AppEntry): ImageBitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        val user = userManager.getUserForSerialNumber(app.userSerial) ?: return null
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(app.packageName, app.activityName))
        val info = launcherApps.resolveActivity(intent, user) ?: return null
        val metrics = ctx.resources.displayMetrics
        val adaptive = info.getIcon(metrics.densityDpi) as? AdaptiveIconDrawable ?: return null
        val mono = adaptive.monochrome?.mutate() ?: return null
        val size = (ICON_DP * metrics.density).roundToInt()
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        // The layer is 108 dp with the visible area in the middle 72 dp; inset so that area fills the bitmap.
        val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).roundToInt()
        mono.setTint(Color.WHITE)
        mono.setBounds(-inset, -inset, size + inset, size + inset)
        mono.draw(Canvas(bmp))
        return bmp.asImageBitmap()
    }

    private companion object {
        const val ICON_DP = 48
    }
}
