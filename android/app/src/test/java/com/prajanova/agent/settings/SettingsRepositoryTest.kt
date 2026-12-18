package com.prajanova.agent.settings

import com.prajanova.agent.brain.llm.LlmOptions

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.prajanova.agent.voice.ListenSensitivity
import com.prajanova.agent.voice.VoicePacing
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

    @Test fun brainOptionsRoundTripAndBadValuesFallBack() = runTest {
        assertEquals(LlmOptions(), repo.settings.first().brain)
        val o = LlmOptions(contextTokens = 16_384, cpu = true, temperature = 0.3, thinkingTokens = 256)
        repo.setBrain(o)
        assertEquals(o, repo.settings.first().brain)
        repo.setBrain(o.copy(contextTokens = 5, temperature = 99.0, thinkingTokens = -4))
        assertEquals(LlmOptions(cpu = true, temperature = LlmOptions.MAX_TEMPERATURE), repo.settings.first().brain)
    }

    @Test fun brainOptionsStayWithinTheModelAndWindow() {
        val o = LlmOptions(contextTokens = 32_768, thinkingTokens = 512)
        assertEquals(o, o.fitting(null))
        assertEquals(4_096, o.fitting(4_096).contextTokens)
        assertEquals(256, o.copy(contextTokens = 2_048).fitting(null).thinkingTokens)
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

    @Test fun voiceTuningDefaultsAndRoundTrip() = runTest {
        val d = repo.settings.first()
        assertEquals("NATURAL", d.voicePacing)
        assertEquals("NORMAL", d.voiceListenSensitivity)
        assertTrue(d.voiceNoiseReduction)

        repo.setVoicePacing(VoicePacing.RELAXED)
        repo.setVoiceListenSensitivity(ListenSensitivity.PATIENT)
        repo.setVoiceNoiseReduction(false)
        val s = repo.settings.first()
        assertEquals("RELAXED", s.voicePacing)
        assertEquals("PATIENT", s.voiceListenSensitivity)
        assertFalse(s.voiceNoiseReduction)
        // An unknown stored preset still resolves to a usable value.
        assertEquals(VoicePacing.NATURAL, VoicePacing.fromName("gone"))
    }

    @Test fun voiceSpeedClampsToAllowedRangeAndSpeakerNonNegative() = runTest {
        repo.setVoiceSpeed(0.5f)
        assertEquals(0.8f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeed(2.0f)
        assertEquals(1.3f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeakerId(-5)
        assertEquals(0, repo.settings.first().voiceSpeakerId)
    }

    @Test fun oldAgyAndCloudValuesAreIgnored() = runTest {
        store.edit {
            it[stringPreferencesKey("brain")] = "AGY"
            it[booleanPreferencesKey("cloud_agent")] = true
            it[stringPreferencesKey("cloud_provider")] = "CLAUDE"
            it[booleanPreferencesKey("use_cloud")] = false
            it[stringSetPreferencesKey("always_allow")] = setOf("prog:ls")
        }
        assertEquals(LauncherSettings(), repo.settings.first())
        repo.setTheme(Theme.LIGHT)
        val keys = store.data.first().asMap().keys.map { it.name }.toSet()
        assertEquals(setOf("theme"), keys)
    }
}
