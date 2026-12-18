package com.prajanova.agent.apps

import android.app.Application
import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppIconLoaderTest {
    private val appCtx: Application get() = ApplicationProvider.getApplicationContext()

    private fun bmp(): ImageBitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ALPHA_8).asImageBitmap()

    private fun entry(pkg: String, serial: Long = 0L) =
        appEntryOf("App", pkg, "Main", serial, serial != 0L)

    @Test fun unresolvableActivityIsNotCached() = runBlocking {
        val cache = LruCache<String, AppIconLoader.Slot>(400)
        val loader = AppIconLoader(appCtx, cache)
        val missing = entry("pkg.missing")
        assertNull(loader.icon(missing))
        assertNull(cache.get(missing.id))
    }

    @Test fun noMonochromeLayerIsCached() = runBlocking {
        val cache = LruCache<String, AppIconLoader.Slot>(400)
        val calls = AtomicInteger(0)
        val loader = AppIconLoader(appCtx, cache, Dispatchers.IO) {
            calls.incrementAndGet()
            AppIconLoader.Rendered(null, cacheable = true)
        }
        val app = entry("pkg.nomono")
        assertNull(loader.icon(app))
        assertNotNull(cache.get(app.id))
        assertNull(loader.icon(app))
        assertEquals(1, calls.get())
    }

    @Test fun concurrentLoadsDeduplicate() = runBlocking(Dispatchers.Default) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val bmp = bmp()
        val loader = AppIconLoader(appCtx, LruCache(400), Dispatchers.IO) {
            calls.incrementAndGet()
            started.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            AppIconLoader.Rendered(bmp, cacheable = true)
        }
        val app = entry("pkg.concurrent")
        val a = async { loader.icon(app) }
        val b = async { loader.icon(app) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        release.countDown()
        val results = awaitAll(a, b)
        assertEquals(1, calls.get())
        assertSame(bmp, results[0])
        assertSame(bmp, results[1])
    }

    @Test fun evictPackageRemovesOnlyMatchingPackageAndBumpsGeneration() {
        val cache = LruCache<String, AppIconLoader.Slot>(400)
        val aPersonal = entry("pkg.a", 0L)
        val aWork = entry("pkg.a", 10L)
        val b = entry("pkg.b", 0L)
        val bmpA = bmp()
        val bmpB = bmp()
        cache.put(aPersonal.id, AppIconLoader.Slot(bmpA))
        cache.put(aWork.id, AppIconLoader.Slot(bmpA))
        cache.put(b.id, AppIconLoader.Slot(bmpB))

        val loader = AppIconLoader(appCtx, cache)
        val genBefore = loader.generation.value
        loader.evictPackage("pkg.a")

        assertNull(loader.peek(aPersonal))
        assertNull(loader.peek(aWork))
        assertSame(bmpB, loader.peek(b))
        assertTrue(loader.generation.value > genBefore)
    }

    @Test fun evictDuringInFlightLoadDoesNotPoisonCache() = runBlocking(Dispatchers.Default) {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val stale = bmp()
        val fresh = bmp()
        val loader = AppIconLoader(appCtx, LruCache(400), Dispatchers.IO) {
            val n = calls.incrementAndGet()
            if (n == 1) {
                started.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS))
                AppIconLoader.Rendered(stale, cacheable = true)
            } else {
                AppIconLoader.Rendered(fresh, cacheable = true)
            }
        }
        val app = entry("pkg.update")
        val first = async { loader.icon(app) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        loader.evictPackage("pkg.update")
        release.countDown()
        first.await()

        assertNull(loader.peek(app))
        assertSame(fresh, loader.icon(app))
        assertEquals(2, calls.get())
    }
}
