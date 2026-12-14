package dev.draco.launcher.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsRepositoryTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var scope: CoroutineScope
    private lateinit var repo: SettingsRepository

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }
        repo = SettingsRepository(store)
    }

    @After fun tearDown() { scope.cancel() }

    @Test fun defaults() = runTest { assertEquals(LauncherSettings(), repo.settings.first()) }

    @Test fun favoritesCappedAtSeven() = runTest {
        repeat(7) { assertTrue(repo.addFavorite("a$it")) }
        assertFalse(repo.addFavorite("x"))
        assertEquals(7, repo.settings.first().favorites.size)
    }

    @Test fun duplicateFavoriteRejected() = runTest {
        assertTrue(repo.addFavorite("a"))
        assertFalse(repo.addFavorite("a"))
        assertEquals(listOf("a"), repo.settings.first().favorites)
    }

    @Test fun favoritesKeepOrderAndMove() = runTest {
        repo.addFavorite("a"); repo.addFavorite("b"); repo.addFavorite("c")
        assertEquals(listOf("a", "b", "c"), repo.settings.first().favorites)
        repo.moveFavorite(0, 2)
        assertEquals(listOf("b", "c", "a"), repo.settings.first().favorites)
        repo.moveFavorite(5, 0) // out of range: ignored
        assertEquals(listOf("b", "c", "a"), repo.settings.first().favorites)
    }

    @Test fun removeFavorite() = runTest {
        repo.addFavorite("a"); repo.addFavorite("b")
        repo.removeFavorite("a")
        assertEquals(listOf("b"), repo.settings.first().favorites)
        repo.removeFavorite("b")
        assertEquals(emptyList<String>(), repo.settings.first().favorites)
    }

    @Test fun hideUnhide() = runTest {
        repo.setHidden("a", true)
        assertEquals(setOf("a"), repo.settings.first().hidden)
        repo.setHidden("a", false)
        assertEquals(emptySet<String>(), repo.settings.first().hidden)
    }

    @Test fun simpleSettingsRoundTrip() = runTest {
        repo.setTheme(Theme.LIGHT)
        repo.setFontScale(FontScale.LARGE)
        repo.setCloudProvider(CloudProvider.CLAUDE)
        repo.setUseCloud(false)
        assertEquals(
            LauncherSettings(theme = Theme.LIGHT, fontScale = FontScale.LARGE, cloudProvider = CloudProvider.CLAUDE, useCloud = false),
            repo.settings.first(),
        )
    }
}
