package dev.draco.launcher.voice

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows

@RunWith(RobolectricTestRunner::class)
class SystemVoiceFallbackTest {

    private lateinit var app: Application

    private class FakePlatformSpeech(
        private val speakReturnCode: Int = TextToSpeech.SUCCESS,
    ) : SystemVoiceFallback.PlatformSpeech {
        var listener: UtteranceProgressListener? = null
        var stopped = false
        var shutdown = false
        var initListener: TextToSpeech.OnInitListener? = null

        override fun setOnUtteranceProgressListener(listener: UtteranceProgressListener) {
            this.listener = listener
        }

        override fun speak(text: String, queueMode: Int, params: Bundle?, utteranceId: String): Int {
            speakCalls++
            return speakReturnCode
        }
        var speakCalls = 0

        override fun stop() {
            stopped = true
        }

        override fun shutdown() {
            shutdown = true
        }
    }

    private class FakePlatformRecognizer : SystemVoiceFallback.PlatformRecognizer {
        var listener: RecognitionListener? = null
        var started = 0
        var stopped = 0
        var destroyed = 0

        override fun setRecognitionListener(listener: RecognitionListener) {
            this.listener = listener
        }

        override fun startListening(intent: Intent) {
            started++
        }

        override fun stopListening() {
            stopped++
        }

        override fun destroy() {
            destroyed++
        }
    }

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun speakErrorInvokesCallbackWithError() {
        val platformTts = FakePlatformSpeech(speakReturnCode = TextToSpeech.ERROR)
        val fallback = SystemVoiceFallback(
            context = app,
            ttsFactory = { _, init ->
                platformTts.initListener = init
                platformTts
            },
            recognizerFactory = { null },
        )

        var errorResult: String? = "unset"
        fallback.speak("hello") { err -> errorResult = err }
        platformTts.initListener?.onInit(TextToSpeech.SUCCESS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNotNull(errorResult)
        assertFalse(fallback.state.value.speaking)
    }

    @Test
    fun utteranceOnStopInvokesCallback() {
        val platformTts = FakePlatformSpeech(speakReturnCode = TextToSpeech.SUCCESS)
        val fallback = SystemVoiceFallback(
            context = app,
            ttsFactory = { _, init ->
                platformTts.initListener = init
                platformTts
            },
            recognizerFactory = { null },
        )

        var callbackCalls = 0
        var errorResult: String? = "unset"
        fallback.speak("hello") { err ->
            callbackCalls++
            errorResult = err
        }
        platformTts.initListener?.onInit(TextToSpeech.SUCCESS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        platformTts.listener?.onStart("draco_1")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fallback.state.value.speaking)

        platformTts.listener?.onStop("draco_1", true)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, callbackCalls)
        assertNull(errorResult)
        assertFalse(fallback.state.value.speaking)
    }

    @Test
    fun startListeningWhileAlreadyListeningInvokesCallbackAndNeverReturnsSilently() {
        val recognizers = mutableListOf<FakePlatformRecognizer>()
        val fallback = SystemVoiceFallback(
            context = app,
            ttsFactory = { _, _ -> FakePlatformSpeech() },
            recognizerFactory = { FakePlatformRecognizer().also { recognizers += it } },
        )

        val firstErrors = mutableListOf<String>()
        fallback.startListening(
            onPartial = {},
            onResult = {},
            onError = { firstErrors += it },
        )
        assertEquals(1, recognizers.size)
        assertTrue(fallback.state.value.listening)

        val secondResults = mutableListOf<String>()
        val secondErrors = mutableListOf<String>()
        fallback.startListening(
            onPartial = {},
            onResult = { secondResults += it },
            onError = { secondErrors += it },
        )

        assertEquals(1, firstErrors.size)
        assertEquals(2, recognizers.size)
        assertTrue(fallback.state.value.listening)

        val bundle = Bundle().apply {
            putStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION, arrayListOf("open settings"))
        }
        recognizers[1].listener?.onResults(bundle)
        assertEquals(listOf("open settings"), secondResults)
        assertTrue(secondErrors.isEmpty())
    }

    @Test
    fun speakingRemainsFalseUntilUtteranceOnStart() {
        val platformTts = FakePlatformSpeech(speakReturnCode = TextToSpeech.SUCCESS)
        val fallback = SystemVoiceFallback(
            context = app,
            ttsFactory = { _, init ->
                platformTts.initListener = init
                platformTts
            },
            recognizerFactory = { null },
        )

        fallback.speak("hello")
        platformTts.initListener?.onInit(TextToSpeech.SUCCESS)
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertEquals(1, platformTts.speakCalls)
        assertFalse(fallback.state.value.speaking)

        platformTts.listener?.onStart("draco_1")
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(fallback.state.value.speaking)
    }
}
