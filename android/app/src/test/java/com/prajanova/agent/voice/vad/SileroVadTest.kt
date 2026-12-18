package com.prajanova.agent.voice.vad

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Model resolution only; the native sherpa `Vad` is never loaded here. */
class SileroVadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun prefersInt8Model() {
        val dir = tmp.newFolder()
        File(dir, "silero_vad.onnx").writeText("x")
        File(dir, "silero_vad.int8.onnx").writeText("x")

        assertEquals("silero_vad.int8.onnx", SileroVad.resolveModelFile(dir).name)
    }

    @Test
    fun acceptsFp32Model() {
        val dir = tmp.newFolder()
        File(dir, "silero_vad.onnx").writeText("x")

        assertEquals("silero_vad.onnx", SileroVad.resolveModelFile(dir).name)
    }

    @Test
    fun rejectsOtherOnnxFiles() {
        val dir = tmp.newFolder()
        File(dir, "tiny-encoder.int8.onnx").writeText("x")

        assertThrows(IllegalArgumentException::class.java) { SileroVad.resolveModelFile(dir) }
    }
}
