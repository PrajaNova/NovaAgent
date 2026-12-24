package com.prajanova.agent.voice.audio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Coordinates exclusive ownership of the single microphone between [Who.WAKE] and [Who.VOICE].
 *
 * [Who.VOICE] always wins: [claimVoice] marks voice as owning the microphone immediately so wake
 * closes its [android.media.AudioRecord], then suspends until wake has called [releaseWake].
 */
class MicOwner {
    enum class Who { WAKE, VOICE }

    private val lock = Any()
    private val _owner = MutableStateFlow<Who?>(null)
    val owner: StateFlow<Who?> = _owner.asStateFlow()

    private val wakeHeld = MutableStateFlow(false)
    private var voiceCount = 0

    /**
     * Claims the microphone for voice. Suspends until an active wake owner has released its
     * microphone, so two [android.media.AudioRecord] instances are never open at once.
     */
    suspend fun claimVoice() {
        val waitForWake = synchronized(lock) {
            voiceCount++
            _owner.value = Who.VOICE
            wakeHeld.value
        }
        if (waitForWake) {
            try {
                wakeHeld.first { !it }
            } catch (t: Throwable) {
                releaseVoice()
                throw t
            }
        }
    }

    /** Releases a prior [claimVoice]. Idempotent when voice does not hold the microphone. */
    fun releaseVoice() {
        synchronized(lock) {
            if (voiceCount > 0) voiceCount--
            if (voiceCount == 0) {
                _owner.value = if (wakeHeld.value) Who.WAKE else null
            }
        }
    }

    /** Attempts to claim the microphone for wake listening; returns false if already claimed. */
    fun tryClaimWake(): Boolean = synchronized(lock) {
        if (voiceCount > 0 || wakeHeld.value) return@synchronized false
        wakeHeld.value = true
        _owner.value = Who.WAKE
        true
    }

    /** Releases a prior [tryClaimWake] after the wake microphone has been closed. */
    fun releaseWake() {
        synchronized(lock) {
            wakeHeld.value = false
            _owner.value = if (voiceCount > 0) Who.VOICE else null
        }
    }

    companion object {
        val shared = MicOwner()
    }
}
