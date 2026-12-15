package dev.draco.launcher.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    private lateinit var store: DataStore<Preferences>

    @Before fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        store = PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "s.preferences_pb") }
        repo = SettingsRepository(store)
    }

    @After fun tearDown() { scope.cancel() }

    @Test fun defaults() = runTest { assertEquals(LauncherSettings(), repo.settings.first()) }

    @Test fun favoritesCappedAtFive() = runTest {
        repeat(5) { assertTrue(repo.addFavorite("a$it")) }
        assertFalse(repo.addFavorite("x"))
        assertEquals(5, repo.settings.first().favorites.size)
    }

    @Test fun oldInstallsWithSevenFavoritesReadAsFive() = runTest {
        store.edit { it[stringPreferencesKey("favorites")] = "a\nb\nc\nd\ne\nf\ng" }
        assertEquals(listOf("a", "b", "c", "d", "e"), repo.settings.first().favorites)
        assertFalse(repo.addFavorite("x"))
        repo.removeFavorite("a")
        assertEquals(listOf("b", "c", "d", "e"), repo.settings.first().favorites)
    }

    @Test fun defaultThemeIsGlass() = runTest { assertEquals(Theme.GLASS, repo.settings.first().theme) }

    @Test fun darkFallsBackToGlass() = runTest {
        store.edit { it[stringPreferencesKey("theme")] = "DARK" }
        assertEquals(Theme.GLASS, repo.settings.first().theme)
    }

    @Test fun unknownThemeFallsBackToGlass() = runTest {
        store.edit { it[stringPreferencesKey("theme")] = "PURPLE" }
        assertEquals(Theme.GLASS, repo.settings.first().theme)
    }

    @Test fun backgroundUriRoundTrip() = runTest {
        assertNull(repo.settings.first().backgroundUri)
        repo.setBackgroundUri("file:///data/bg.jpg")
        assertEquals("file:///data/bg.jpg", repo.settings.first().backgroundUri)
        repo.setBackgroundUri(null)
        assertNull(repo.settings.first().backgroundUri)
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
        repo.setBrain(Brain.AGY)
        repo.setVoiceReply(false)
        repo.setVoiceHandsFree(true)
        repo.setVoiceAlwaysSpeak(true)
        repo.setVoiceHindi(true)
        repo.setVoiceSpeakerId(3)
        repo.setVoiceSpeed(1.2f)
        repo.setTalkHintShown(true)
        assertEquals(
            LauncherSettings(
                theme = Theme.LIGHT,
                fontScale = FontScale.LARGE,
                cloudProvider = CloudProvider.CLAUDE,
                useCloud = false,
                brain = Brain.AGY,
                cloudAgent = true, // derived: a stored AGY brain keeps the cloud agent on
                voiceReply = false,
                voiceHandsFree = true,
                voiceAlwaysSpeak = true,
                voiceHindi = true,
                voiceSpeakerId = 3,
                voiceSpeed = 1.2f,
                talkHintShown = true,
            ),
            repo.settings.first(),
        )
    }

    @Test fun voiceSpeedClampsToAllowedRangeAndSpeakerNonNegative() = runTest {
        repo.setVoiceSpeed(0.5f)
        assertEquals(0.8f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeed(2.0f)
        assertEquals(1.3f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeakerId(-5)
        assertEquals(0, repo.settings.first().voiceSpeakerId)
    }

    @Test fun storedTermuxProviderMigratesToAgyBrain() = runTest {
        store.edit { it[stringPreferencesKey("cloud_provider")] = "TERMUX_AGY" }
        val migrated = repo.settings.first()
        assertEquals(Brain.AGY, migrated.brain)
        assertEquals(CloudProvider.NONE, migrated.cloudProvider)
    }

    @Test fun phoneIsTheDefaultBrain() = runTest {
        assertEquals(Brain.PHONE, repo.settings.first().brain)
        assertEquals(listOf(Brain.PHONE, Brain.AGY), Brain.entries)
    }

    @Test fun storedAutoOnDeviceAndUnknownBrainsMigrateToPhone() = runTest {
        for (old in listOf("AUTO", "ON_DEVICE", "SOMETHING_ELSE")) {
            store.edit { it[stringPreferencesKey("brain")] = old }
            assertEquals(old, Brain.PHONE, repo.settings.first().brain)
        }
        store.edit { it[stringPreferencesKey("brain")] = "AGY" }
        assertEquals(Brain.AGY, repo.settings.first().brain)
    }

    @Test fun cloudAgentIsOffForNewInstallsAndThePickerShowsOnlyPhone() = runTest {
        val s = repo.settings.first()
        assertFalse(s.cloudAgent)
        assertEquals(listOf(Brain.PHONE), s.brainChoices)
    }

    @Test fun existingAgyUsersKeepTheCloudAgentOn() = runTest {
        store.edit { it[stringPreferencesKey("brain")] = "AGY" }
        val s = repo.settings.first()
        assertTrue(s.cloudAgent)
        assertEquals(Brain.AGY, s.brain)
        assertEquals(listOf(Brain.PHONE, Brain.AGY), s.brainChoices)
    }

    @Test fun legacyTermuxUsersKeepTheCloudAgentOn() = runTest {
        store.edit { it[stringPreferencesKey("cloud_provider")] = "TERMUX_AGY" }
        val s = repo.settings.first()
        assertTrue(s.cloudAgent)
        assertEquals(Brain.AGY, s.brain)
    }

    @Test fun existingAgyUserSwitchingToPhoneKeepsCloudAgentOn() = runTest {
        store.edit { it[stringPreferencesKey("brain")] = "AGY" }
        repo.setBrain(Brain.PHONE)
        val s = repo.settings.first()
        assertTrue(s.cloudAgent)
        assertEquals(Brain.PHONE, s.brain)
        assertEquals(listOf(Brain.PHONE, Brain.AGY), s.brainChoices)
    }

    @Test fun legacyTermuxUserSwitchingToPhoneKeepsCloudAgentOn() = runTest {
        store.edit { it[stringPreferencesKey("cloud_provider")] = "TERMUX_AGY" }
        repo.setBrain(Brain.PHONE)
        val s = repo.settings.first()
        assertTrue(s.cloudAgent)
        assertEquals(Brain.PHONE, s.brain)
        assertEquals(listOf(Brain.PHONE, Brain.AGY), s.brainChoices)
    }

    @Test fun enablingTheCloudAgentShowsAgyInThePicker() = runTest {
        repo.setCloudAgent(true)
        val s = repo.settings.first()
        assertTrue(s.cloudAgent)
        assertEquals(Brain.PHONE, s.brain)
        assertEquals(listOf(Brain.PHONE, Brain.AGY), s.brainChoices)
    }

    @Test fun turningTheCloudAgentOffWhileAgyIsSelectedSwitchesToPhone() = runTest {
        repo.setCloudAgent(true)
        repo.setBrain(Brain.AGY)
        repo.setCloudAgent(false)
        val s = repo.settings.first()
        assertFalse(s.cloudAgent)
        assertEquals(Brain.PHONE, s.brain)
        assertEquals(listOf(Brain.PHONE), s.brainChoices)
        // Turning it back on doesn't silently bring agy back.
        repo.setCloudAgent(true)
        assertEquals(Brain.PHONE, repo.settings.first().brain)
    }

    @Test fun agyIsNeverTheBrainWhileTheCloudAgentIsOff() = runTest {
        repo.setCloudAgent(false)
        repo.setBrain(Brain.AGY)
        assertEquals(Brain.PHONE, repo.settings.first().brain)
    }

    @Test fun alwaysAllowRoundTrip() = runTest {
        assertEquals(emptySet<String>(), repo.settings.first().alwaysAllow)
        repo.addAlwaysAllow("prog:ls")
        repo.addAlwaysAllow("prog:termux-battery-status")
        repo.addAlwaysAllow("   ")
        assertEquals(
            setOf("prog:ls", "prog:termux-battery-status"),
            repo.settings.first().alwaysAllow,
        )
        repo.removeAlwaysAllow("prog:ls")
        assertEquals(setOf("prog:termux-battery-status"), repo.settings.first().alwaysAllow)
        repo.clearAlwaysAllow()
        assertEquals(emptySet<String>(), repo.settings.first().alwaysAllow)
    }

    @Test fun staleToolKeysAreDroppedAndNeverAdded() = runTest {
        store.edit {
            it[stringSetPreferencesKey("always_allow")] = setOf(
                "tool:File ../../../data/data/com.termux/files/home/.gemini/skills/phone-agent/SKILL.md",
                "tool:find_files",
                "prog:termux-battery-status",
            )
        }
        assertEquals(setOf("prog:termux-battery-status"), repo.settings.first().alwaysAllow)
        repo.addAlwaysAllow("tool:read_file")
        assertEquals(setOf("prog:termux-battery-status"), repo.settings.first().alwaysAllow)
        // The next allow-list write also purges the stale keys from storage.
        repo.addAlwaysAllow("prog:ls")
        assertEquals(setOf("prog:termux-battery-status", "prog:ls"), store.data.first()[stringSetPreferencesKey("always_allow")])
    }

    @Test fun scopedFileToolKeysAreKeptAndLegacyOnesPurged() = runTest {
        store.edit {
            it[stringSetPreferencesKey("always_allow")] = setOf(
                "tool:read_file",
                "tool:read_file@shared",
                "tool:find_files@shared",
                "tool:evil@shared",
                "tool:read_file@everywhere",
                "prog:ls",
            )
        }
        assertEquals(setOf("tool:read_file@shared", "tool:find_files@shared", "prog:ls"), repo.settings.first().alwaysAllow)
        repo.addAlwaysAllow("tool:read_file_text@shared")
        repo.addAlwaysAllow("tool:list_dir@shared") // no real agy shape: the policy never offers it
        repo.addAlwaysAllow("tool:find_files")
        repo.addAlwaysAllow("prog:ls prog:grep") // composite prompt keys are split by the engine, never stored
        repo.addAlwaysAllow("prog:a\nb")
        assertEquals(
            setOf("tool:read_file@shared", "tool:find_files@shared", "prog:ls", "tool:read_file_text@shared"),
            store.data.first()[stringSetPreferencesKey("always_allow")],
        )
    }
}
