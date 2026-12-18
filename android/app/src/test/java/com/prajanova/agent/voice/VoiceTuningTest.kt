package com.prajanova.agent.voice

import org.junit.Assert.assertEquals
import org.junit.Test

class VoiceTuningTest {
    @Test
    fun pacingGaps() {
        assertEquals(0, VoicePacing.TIGHT.gapMs)
        assertEquals(250, VoicePacing.NATURAL.gapMs)
        assertEquals(450, VoicePacing.RELAXED.gapMs)
    }

    @Test
    fun sensitivityEndSilence() {
        assertEquals(700, ListenSensitivity.QUICK.endSilenceMs)
        assertEquals(1200, ListenSensitivity.NORMAL.endSilenceMs)
        assertEquals(1600, ListenSensitivity.PATIENT.endSilenceMs)
    }

    @Test
    fun fromNameFallsBackToDefault() {
        assertEquals(VoicePacing.NATURAL, VoicePacing.fromName(null))
        assertEquals(VoicePacing.NATURAL, VoicePacing.fromName("bogus"))
        assertEquals(VoicePacing.RELAXED, VoicePacing.fromName("RELAXED"))
        assertEquals(ListenSensitivity.NORMAL, ListenSensitivity.fromName(null))
        assertEquals(ListenSensitivity.NORMAL, ListenSensitivity.fromName("bogus"))
        assertEquals(ListenSensitivity.PATIENT, ListenSensitivity.fromName("PATIENT"))
    }

    @Test
    fun maxUtteranceIsThirtySeconds() {
        assertEquals(30_000, VoiceTuning.MAX_UTTERANCE_MS)
    }
}
