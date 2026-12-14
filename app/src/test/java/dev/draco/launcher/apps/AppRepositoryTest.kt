package dev.draco.launcher.apps

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppRepositoryTest {

    private class FakeAppSource(var list: List<AppEntry>) : AppSource {
        private var cb: (() -> Unit)? = null
        var loads = 0
        var unregistered = false
        override fun load(): List<AppEntry> { loads++; return list }
        override fun observeChanges(onChange: () -> Unit): () -> Unit {
            cb = onChange
            return { unregistered = true; cb = null }
        }
        fun fire() { cb?.invoke() }
    }

    private fun app(label: String, pkg: String = "pkg.${label.lowercase()}") =
        appEntryOf(label, pkg, "Main", 0L, false)

    private fun TestScope.repo(src: AppSource): AppRepository {
        val d = StandardTestDispatcher(testScheduler)
        return AppRepository(src, this, d)
    }

    @Test fun loadsSorted() = runTest {
        val r = repo(FakeAppSource(listOf(app("b"), app("A"), app("c"))))
        r.start()
        runCurrent()
        assertEquals(listOf("A", "b", "c"), r.apps.value.map { it.label })
    }

    @Test fun reloadsOnPackageChange() = runTest {
        val src = FakeAppSource(listOf(app("a")))
        val r = repo(src)
        r.start(); runCurrent()
        val n = app("new")
        src.list = src.list + n
        src.fire()
        advanceTimeBy(301); runCurrent()
        assertTrue(n in r.apps.value)
        assertEquals(n, r.find(n.id))
    }

    @Test fun removedAppDisappears() = runTest {
        val a = app("a"); val b = app("b")
        val src = FakeAppSource(listOf(a, b))
        val r = repo(src)
        r.start(); runCurrent()
        src.list = listOf(b)
        src.fire()
        advanceTimeBy(301); runCurrent()
        assertFalse(a in r.apps.value)
        assertNull(r.find(a.id))
    }

    @Test fun burstOfChangesReloadsOnce() = runTest {
        val src = FakeAppSource(listOf(app("a")))
        val r = repo(src)
        r.start(); runCurrent()
        val before = src.loads
        repeat(5) { src.fire(); advanceTimeBy(100) }
        advanceTimeBy(301); runCurrent()
        assertEquals(before + 1, src.loads)
    }

    @Test fun noReloadBeforeDebounce() = runTest {
        val src = FakeAppSource(listOf(app("a")))
        val r = repo(src)
        r.start(); runCurrent()
        src.list = src.list + app("x")
        src.fire()
        advanceTimeBy(200); runCurrent()
        assertEquals(1, r.apps.value.size)
    }

    @Test fun idFormat() {
        val e = appEntryOf("Gmail", "com.google.gm", "com.google.gm.Main", 10L, true)
        assertEquals("com.google.gm/com.google.gm.Main#10", e.id)
        assertEquals(10L, e.userSerial)
        assertTrue(e.isWork)
    }
}
