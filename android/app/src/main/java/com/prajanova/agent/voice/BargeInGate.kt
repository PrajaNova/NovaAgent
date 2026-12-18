package com.prajanova.agent.voice

/**
 * Decides whether sound heard while the assistant is speaking is the user interrupting, or the assistant
 * hearing itself. Android's stock echo canceller does not remove the assistant's voice on the S22 Ultra
 * (measured: the mic read 0.102 while the assistant played at 0.086), so a voice detector alone fires on the
 * assistant's own speech. This gate trusts only sound that is clearly louder than what is being played.
 *
 * It interrupts when, for [framesNeeded] frames in a row, the voice detector hears speech and the mic level
 * is at least [minRms] and at least [ratio] times the assistant's recent output level. "Recent" is the peak over
 * the last [HOLD_FRAMES] frames, because the echo trails the audio that was written and the output level dips to
 * zero between words. Nothing counts during the first [graceMs] of playback, while echo is strongest. Frames must
 * be fed continuously from when playback starts, including during the grace period. Call from one thread.
 *
 * ponytail: level only. At high volume (measured: the mic hears about 3x the output) a normal voice is no louder than
 * the echo, so it cannot interrupt; the Stop button still does. Interrupting by voice there needs real echo cancelling.
 */
class BargeInGate(
    private val graceMs: Long = GRACE_MS,
    private val minRms: Float = MIN_RMS,
    private val ratio: Float = RATIO,
    private val framesNeeded: Int = FRAMES_NEEDED,
) {
    private var run = 0
    private val recentOutput = FloatArray(HOLD_FRAMES)
    private var next = 0
    private var graceMic = 0f
    private var graceOutput = 0f

    /** [elapsedMs] since playback started; [vadSpeech] from the voice detector; levels are RMS in 0..1. */
    fun onFrame(elapsedMs: Long, vadSpeech: Boolean, micRms: Float, outputLevel: Float): Boolean {
        recentOutput[next] = outputLevel
        next = (next + 1) % HOLD_FRAMES
        if (elapsedMs < graceMs) {
            graceMic = maxOf(graceMic, micRms)
            graceOutput = maxOf(graceOutput, outputLevel)
            run = 0
            return false
        }
        val recentPeak = recentOutput.max()
        // How loudly the mic hears the assistant depends on the volume setting, so it is measured during the grace.
        val echoGain = if (graceOutput > 0f) maxOf(1f, graceMic / graceOutput) else 1f
        val loudEnough = micRms >= minRms && micRms >= ratio * echoGain * recentPeak
        run = if (vadSpeech && loudEnough) run + 1 else 0
        return run >= framesNeeded
    }

    companion object {
        const val GRACE_MS = 1500L
        const val MIN_RMS = 0.04f
        const val RATIO = 1.5f
        const val FRAMES_NEEDED = 5

        /** About 1 s of 32 ms frames: a 0.3 s chunk plus the 0.4 s it takes to reach the mic, with room to spare. */
        const val HOLD_FRAMES = 32
    }
}
