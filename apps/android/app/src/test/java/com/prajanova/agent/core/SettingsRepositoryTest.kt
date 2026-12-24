package com.prajanova.agent.core


import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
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
        assertEquals(LlmOptions(), repo.brainFor("gemma-4").first())
        val custom = LlmOptions(contextTokens = 6_000, cpu = true, temperature = 0.3, thinkingTokens = 750)
        repo.setBrainFor("gemma-4", custom)
        assertEquals(custom, repo.brainFor("gemma-4").first())

        val maxBounds = LlmOptions(contextTokens = 32_768, cpu = false, temperature = 0.7, thinkingTokens = 4_096)
        repo.setBrainFor("gemma-4", maxBounds)
        assertEquals(maxBounds, repo.brainFor("gemma-4").first())

        val minBounds = LlmOptions(contextTokens = 1_024, cpu = false, temperature = 0.0, thinkingTokens = 0)
        repo.setBrainFor("gemma-4", minBounds)
        assertEquals(minBounds, repo.brainFor("gemma-4").first())

        repo.setBrainFor("gemma-4", custom.copy(contextTokens = 5, temperature = 99.0, thinkingTokens = -4))
        assertEquals(LlmOptions(cpu = true, temperature = LlmOptions.MAX_TEMPERATURE), repo.brainFor("gemma-4").first())

        repo.setBrainFor("gemma-4", custom.copy(contextTokens = 40_000, thinkingTokens = 2_000))
        assertEquals(LlmOptions(cpu = true, temperature = 0.3, thinkingTokens = 0), repo.brainFor("gemma-4").first())
    }

    @Test fun parseTokenInputHandlesValidAndInvalidStrings() {
        assertEquals(8_192, parseTokenInput("8192"))
        assertEquals(8_192, parseTokenInput("8,192"))
        assertEquals(8_192, parseTokenInput("8k"))
        assertNull(parseTokenInput(""))
        assertNull(parseTokenInput("abc"))
        assertNull(parseTokenInput("-5"))
    }

    @Test fun brainOptionsAreIndependentPerModel() = runTest {
        val a = LlmOptions(contextTokens = 16_384, cpu = true, temperature = 0.2, thinkingTokens = 512)
        val b = LlmOptions(contextTokens = 4_096, cpu = false, temperature = 1.1, thinkingTokens = 128)
        repo.setBrainFor("model-a", a)
        repo.setBrainFor("model-b", b)
        assertEquals(a, repo.brainFor("model-a").first())
        assertEquals(b, repo.brainFor("model-b").first())
        assertEquals(LlmOptions(), repo.brainFor("model-c").first())
    }

    @Test fun brainOptionsFallBackToOldGlobalValues() = runTest {
        store.edit {
            it[intPreferencesKey("brain_context_tokens")] = 16_384
            it[booleanPreferencesKey("brain_cpu")] = true
            it[floatPreferencesKey("brain_temperature")] = 0.4f
            it[intPreferencesKey("brain_thinking_tokens")] = 256
        }
        val legacy = LlmOptions(contextTokens = 16_384, cpu = true, temperature = 0.4, thinkingTokens = 256)
        assertEquals(legacy, repo.brainFor("model-a").first())

        val override = LlmOptions(contextTokens = 2_048, cpu = false, temperature = 0.9, thinkingTokens = 0)
        repo.setBrainFor("model-a", override)
        assertEquals(override, repo.brainFor("model-a").first())
        assertEquals(legacy, repo.brainFor("model-b").first())
    }

    @Test fun clearBrainForRemovesOnlyThatModel() = runTest {
        val a = LlmOptions(contextTokens = 16_384, cpu = true, temperature = 0.3, thinkingTokens = 256)
        val b = LlmOptions(contextTokens = 4_096, cpu = false, temperature = 1.0, thinkingTokens = 128)
        repo.setBrainFor("model-a", a)
        repo.setBrainFor("model-b", b)
        repo.clearBrainFor("model-a")
        assertEquals(LlmOptions(), repo.brainFor("model-a").first())
        assertEquals(b, repo.brainFor("model-b").first())
    }

    @Test(expected = IllegalArgumentException::class)
    fun brainForRejectsInvalidModelId() {
        repo.brainFor("bad:id")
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

    @Test fun simpleSettingsRoundTrip() = runTest {
        repo.setTheme(Theme.LIGHT)
        repo.setFontScale(FontScale.LARGE)
        repo.setVoiceReply(false)
        repo.setVoiceHandsFree(true)
        repo.setVoiceName("male")
        repo.setVoiceEngine(com.prajanova.agent.voice.VoiceEngineChoice.PACK)
        repo.setVoiceSpeakerId(3)
        repo.setVoiceSpeed(1.2f)
        repo.setTalkHintShown(true)
        assertEquals(
            LauncherSettings(
                theme = Theme.LIGHT,
                fontScale = FontScale.LARGE,
                voiceReply = false,
                voiceHandsFree = true,
                voiceName = "male",
                voiceEngine = "PACK",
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
        assertEquals("AUTO", repo.settings.first().voiceEngine)
        repo.setVoiceSpeed(0.5f)
        assertEquals(0.8f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeed(2.0f)
        assertEquals(1.3f, repo.settings.first().voiceSpeed, 0.001f)
        repo.setVoiceSpeakerId(-5)
        assertEquals(0, repo.settings.first().voiceSpeakerId)
    }

    @Test fun voiceIsFemaleByDefaultAndOnlyKnownVoicesAreSaved() = runTest {
        assertEquals("female", repo.settings.first().voiceName)
        repo.setVoiceName("male")
        assertEquals("male", repo.settings.first().voiceName)
        repo.setVoiceName("robot")
        assertEquals("male", repo.settings.first().voiceName)
        store.edit { it[stringPreferencesKey("voice_name")] = "gone" }
        assertEquals("female", repo.settings.first().voiceName)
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
