package com.prajanova.agent.voice

import com.prajanova.agent.core.LauncherSettings
import kotlinx.coroutines.flow.Flow

enum class VoicePhase { Idle, Listening, Thinking, Speaking }

/** Minimal identity snapshot of an actionable card for spoken confirmation safety checks. */
sealed interface VisibleVoiceCard {
    val turnId: Long
    val cardId: String
    val shownAtMs: Long

    data class Confirm(
        override val turnId: Long,
        override val cardId: String,
        override val shownAtMs: Long,
        val voiceConfirmable: Boolean,
    ) : VisibleVoiceCard

    data class Other(
        override val turnId: Long,
        override val cardId: String,
        override val shownAtMs: Long,
    ) : VisibleVoiceCard
}

data class SpeechTurnEvent(val turnId: Long, val fromVoice: Boolean)

/** Contract between [VoiceController] and the chat ViewModel. */
interface VoiceChatHost {
    fun currentSettings(): LauncherSettings
    val speechTurns: Flow<SpeechTurnEvent>
    fun speechFlowFor(turnId: Long): Flow<String>?
    fun visibleVoiceCard(): VisibleVoiceCard?
    /** Starts a turn from [text], transcribed from the recording at [audioPath] (heard by the model too). */
    fun submitFromVoice(text: String, audioPath: String?): Long?
    fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean
    fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean
    fun markMoreOnScreen(turnId: Long)
}
