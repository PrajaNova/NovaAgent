package com.prajanova.agent.apps

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.UserHandle
import android.os.UserManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.roundToInt

/**
 * Loads Android 13+ themed (monochrome) app icons, drawn white at 48 dp, off the main thread.
 * Bitmaps are ALPHA_8 (the glyph's shape only), so the UI tints them with the theme colour and each costs a
 * quarter of an ARGB bitmap. Apps without a usable monochrome layer get null; the UI shows the first letter.
 * Opaque bitmap layers (which would draw as a white square) are re-drawn with luminance as alpha, see
 * [IconCoverage]. Concurrent loads of one app share a single render; a package change evicts its icons.
 */
class AppIconLoader internal constructor(
    context: Context,
    private val cache: LruCache<String, Slot> = LruCache(400),
    io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(4),
    private val customRender: ((AppEntry) -> Rendered)? = null,
) {
    constructor(
        context: Context,
        cache: LruCache<String, Slot> = LruCache(400),
    ) : this(context, cache, Dispatchers.IO.limitedParallelism(4), null)

    /** A cached result; [bitmap] is null when the app has no usable monochrome icon. */
    class Slot(val bitmap: ImageBitmap?)

    /** [cacheable] is false for transient failures (locked profile, activity not resolvable yet). */
    internal class Rendered(val bitmap: ImageBitmap?, val cacheable: Boolean)

    private val ctx = context.applicationContext
    private val launcherApps by lazy { ctx.getSystemService(LauncherApps::class.java) }
    private val userManager by lazy { ctx.getSystemService(UserManager::class.java) }
    private val scope = CoroutineScope(SupervisorJob() + io)
    private val inFlight = ConcurrentHashMap<String, Deferred<ImageBitmap?>>()

    private val _generation = MutableStateFlow(0)

    /** Bumped when icons are evicted, so visible icons reload. */
    val generation: StateFlow<Int> = _generation

    private var callback: LauncherApps.Callback? = null

    /** Evicts a package's icons whenever LauncherApps reports it added, changed or removed. Main thread. */
    fun startObserving() {
        if (callback != null) return
        val cb = object : LauncherApps.Callback() {
            override fun onPackageRemoved(packageName: String, user: UserHandle) = evictPackage(packageName)
            override fun onPackageAdded(packageName: String, user: UserHandle) = evictPackage(packageName)
            override fun onPackageChanged(packageName: String, user: UserHandle) = evictPackage(packageName)
            override fun onPackagesAvailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) =
                packageNames.forEach(::evictPackage)
            override fun onPackagesUnavailable(packageNames: Array<out String>, user: UserHandle, replacing: Boolean) =
                packageNames.forEach(::evictPackage)
        }
        launcherApps.registerCallback(cb)
        callback = cb
    }

    fun stopObserving() {
        callback?.let { launcherApps.unregisterCallback(it) }
        callback = null
    }

    fun evictPackage(packageName: String) {
        val prefix = "$packageName/"
        for (key in cache.snapshot().keys) if (key.startsWith(prefix)) cache.remove(key)
        for (key in inFlight.keys) if (key.startsWith(prefix)) inFlight.remove(key)
        _generation.update { it + 1 }
    }

    /** The cached icon, without loading; lets the UI draw a known icon on its first frame. */
    fun peek(app: AppEntry): ImageBitmap? = cache.get(app.id)?.bitmap

    suspend fun icon(app: AppEntry): ImageBitmap? {
        cache.get(app.id)?.let { return it.bitmap }
        val job = inFlight.computeIfAbsent(app.id) {
            scope.async {
                try {
                    load(app)
                } finally {
                    inFlight.remove(app.id)
                }
            }
        }
        return job.await()
    }

    /** Drops every cached icon. */
    fun clear() {
        cache.evictAll()
        inFlight.clear()
        _generation.update { it + 1 }
    }

    private fun load(app: AppEntry): ImageBitmap? {
        val gen = _generation.value
        val r = try {
            customRender?.invoke(app) ?: render(app)
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            Rendered(null, cacheable = false)
        }
        if (r.cacheable && _generation.value == gen) cache.put(app.id, Slot(r.bitmap))
        return r.bitmap
    }

    private fun render(app: AppEntry): Rendered {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return Rendered(null, true)
        val user = userManager.getUserForSerialNumber(app.userSerial) ?: return Rendered(null, false)
        val intent = Intent(Intent.ACTION_MAIN)
            .addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(ComponentName(app.packageName, app.activityName))
        val info = launcherApps.resolveActivity(intent, user) ?: return Rendered(null, false)
        val metrics = ctx.resources.displayMetrics
        val adaptive = info.getIcon(metrics.densityDpi) as? AdaptiveIconDrawable ?: return Rendered(null, true)
        val mono = adaptive.monochrome?.mutate() ?: return Rendered(null, true)
        val size = (ICON_DP * metrics.density).roundToInt()

        mono.setTint(Color.WHITE)
        val plain = draw(mono, size)
        val bitmap = when (IconCoverage.decide(IconCoverage.coverage(alphas(plain), size))) {
            IconCoverage.Decision.USE -> plain
            IconCoverage.Decision.LETTER -> null
            IconCoverage.Decision.TRY_LUMINANCE -> {
                mono.setTintList(null)
                mono.colorFilter = LUMINANCE_TO_ALPHA
                draw(mono, size).takeIf { IconCoverage.usable(IconCoverage.coverage(alphas(it), size)) }
            }
        }
        return Rendered(bitmap?.asImageBitmap(), true)
    }

    /** The layer is 108 dp with the visible area in the middle 72 dp; inset so that area fills the bitmap. */
    private fun draw(d: Drawable, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ALPHA_8)
        val inset = (size * AdaptiveIconDrawable.getExtraInsetFraction()).roundToInt()
        d.setBounds(-inset, -inset, size + inset, size + inset)
        d.draw(Canvas(bmp))
        return bmp
    }

    private fun alphas(bmp: Bitmap): IntArray {
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        for (i in px.indices) px[i] = px[i] ushr 24
        return px
    }

    private companion object {
        const val ICON_DP = 48

        /** White, with alpha = luminance (as Launcher3's MonochromeIconFactory): dark marks become holes. */
        val LUMINANCE_TO_ALPHA = ColorMatrixColorFilter(
            ColorMatrix(
                floatArrayOf(
                    0f, 0f, 0f, 0f, 255f,
                    0f, 0f, 0f, 0f, 255f,
                    0f, 0f, 0f, 0f, 255f,
                    0.2126f, 0.7152f, 0.0722f, 0f, 0f,
                ),
            ),
        )
    }
}
