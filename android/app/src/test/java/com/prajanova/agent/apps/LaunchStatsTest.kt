package com.prajanova.agent.apps

import android.content.pm.ApplicationInfo
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LaunchStatsTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var stats: LaunchStats

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        stats = LaunchStats(PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "l.preferences_pb") })
    }

    @After fun tearDown() { scope.cancel() }

    @Test fun emptyByDefault() = runTest { assertTrue(stats.recent.first().isEmpty()) }

    @Test fun recentTop4ByCount() = runTest {
        repeat(3) { stats.record("a") }
        stats.record("b")
        repeat(2) { stats.record("c") }
        stats.record("d")
        stats.record("e")
        val recent = stats.recent.first()
        assertEquals(4, recent.size)
        assertEquals(listOf("a", "c", "e"), recent.take(3))
        // b, d and e all have one launch; e was launched last so it wins the tie, then d.
        assertEquals("d", recent[3])
    }

    @Test fun rankedKeepsEveryId() = runTest {
        listOf("a", "b", "c", "d", "e").forEach { stats.record(it) }
        assertEquals(listOf("e", "d", "c", "b", "a"), stats.ranked.first())
    }

    @Test fun idsWithSeparatorsSurvive() = runTest {
        stats.record("com.x/com.x.Main#10")
        assertEquals(listOf("com.x/com.x.Main#10"), stats.recent.first())
    }

    @Test fun categoryMapping() {
        assertEquals(AppCategory.MEDIA, categoryOf(ApplicationInfo.CATEGORY_AUDIO))
        assertEquals(AppCategory.MEDIA, categoryOf(ApplicationInfo.CATEGORY_VIDEO))
        assertEquals(AppCategory.MEDIA, categoryOf(ApplicationInfo.CATEGORY_IMAGE))
        assertEquals(AppCategory.SOCIAL, categoryOf(ApplicationInfo.CATEGORY_SOCIAL))
        assertEquals(AppCategory.PRODUCTIVITY, categoryOf(ApplicationInfo.CATEGORY_PRODUCTIVITY))
        assertEquals(AppCategory.GAMES, categoryOf(ApplicationInfo.CATEGORY_GAME))
        assertEquals(AppCategory.MAPS, categoryOf(ApplicationInfo.CATEGORY_MAPS))
        assertEquals(AppCategory.NEWS, categoryOf(ApplicationInfo.CATEGORY_NEWS))
        assertEquals(AppCategory.OTHER, categoryOf(ApplicationInfo.CATEGORY_ACCESSIBILITY))
        assertEquals(AppCategory.OTHER, categoryOf(-1))
    }

    @Test fun appEntryCategoryDefaultsToOther() {
        assertEquals(AppCategory.OTHER, appEntryOf("X", "p", "Main", 0L, false).category)
    }
}
