package com.prajanova.agent.ui.chat

import com.prajanova.agent.voice.PERMISSION_ARM_MS
import com.prajanova.agent.voice.SpeechTurnEvent
import com.prajanova.agent.voice.VisibleVoiceCard
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.flow

/**
 * The chat's side of voice: one speech channel per turn for the voice controller to read aloud, and which
 * card a spoken yes or no may answer (never before its tap guard).
 */
internal class HomeVoiceHost(
    private val chat: ChatThread,
    private val uptimeMs: () -> Long,
    private val confirm: (Long) -> Unit,
    private val cancel: (Long) -> Unit,
) {
    private val _speechTurns = MutableSharedFlow<SpeechTurnEvent>(extraBufferCapacity = 16)
    val speechTurns: Flow<SpeechTurnEvent> = _speechTurns.asSharedFlow()
    private val speechChannels = mutableMapOf<Long, Channel<String>>()

    /** Opens [turnId]'s speech channel, closing the oldest ones beyond [SPEECH_CHANNEL_LIMIT]. */
    fun open(turnId: Long) {
        speechChannels[turnId] = Channel(Channel.UNLIMITED)
        while (speechChannels.size > SPEECH_CHANNEL_LIMIT) {
            val oldest = speechChannels.keys.firstOrNull { it != turnId } ?: break
            speechChannels.remove(oldest)?.close()
        }
    }

    fun announce(turnId: Long, fromVoice: Boolean) {
        _speechTurns.tryEmit(SpeechTurnEvent(turnId, fromVoice = fromVoice))
    }

    fun send(turnId: Long, text: String) {
        speechChannels[turnId]?.trySend(text)
    }

    fun close(turnId: Long) {
        speechChannels[turnId]?.close()
    }

    fun closeAll() {
        speechChannels.values.forEach { it.close() }
        speechChannels.clear()
    }

    fun speechFlowFor(turnId: Long): Flow<String>? {
        val ch = speechChannels[turnId] ?: return null
        return flow {
            try {
                for (delta in ch) emit(delta)
            } finally {
                speechChannels.remove(turnId, ch)
            }
        }
    }

    fun visibleVoiceCard(): VisibleVoiceCard? {
        val l = chat.local.value
        val turnId = l.actionableTurnId ?: return null
        val card = (l.thread.getOrNull(findAgentIndex(l.thread, turnId)) as? ThreadItem.AgentItem)?.card ?: return null
        return when (card) {
            is AgentCard.Confirm -> VisibleVoiceCard.Confirm(
                turnId = turnId,
                cardId = "confirm:$turnId:${card.id}",
                shownAtMs = card.shownAtMs,
                voiceConfirmable = card.voiceConfirmable,
            )
            is AgentCard.ChooseContact -> VisibleVoiceCard.Other(
                turnId = turnId,
                cardId = "contact:$turnId:${System.identityHashCode(card)}",
                shownAtMs = card.shownAtMs,
            )
            is AgentCard.NeedsPermission -> VisibleVoiceCard.Other(
                turnId = turnId,
                cardId = "perm-req:$turnId:${card.requestSeq}",
                shownAtMs = card.shownAtMs,
            )
            is AgentCard.Stream -> {
                if (!card.running) return null
                when (val tool = card.toolCard) {
                    is AgentCard.Confirm -> VisibleVoiceCard.Confirm(
                        turnId = turnId,
                        cardId = "stream-confirm:$turnId:${tool.id}",
                        shownAtMs = card.toolCardShownAtMs,
                        voiceConfirmable = tool.voiceConfirmable,
                    )
                    is AgentCard.ChooseContact -> VisibleVoiceCard.Other(
                        turnId = turnId,
                        cardId = "stream-contact:$turnId:${System.identityHashCode(tool)}",
                        shownAtMs = card.toolCardShownAtMs,
                    )
                    is AgentCard.NeedsPermission -> VisibleVoiceCard.Other(
                        turnId = turnId,
                        cardId = "stream-perm-req:$turnId:${tool.requestSeq}",
                        shownAtMs = card.toolCardShownAtMs,
                    )
                    else -> null
                }
            }
            else -> null
        }
    }

    fun confirmFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val visible = visibleVoiceCard() ?: return false
        if (visible.turnId != turnId || visible.cardId != expectedCardId) return false
        if (visible !is VisibleVoiceCard.Confirm || !visible.voiceConfirmable) return false
        if (uptimeMs() - visible.shownAtMs < PERMISSION_ARM_MS) return false
        if (chat.agentCard(turnId) is AgentCard.Confirm) {
            speechChannels[turnId]?.close()
            speechChannels[turnId] = Channel(Channel.UNLIMITED)
            _speechTurns.tryEmit(SpeechTurnEvent(turnId, fromVoice = true))
        }
        confirm(turnId)
        return true
    }

    fun cancelFromVoice(turnId: Long, expectedCardId: String): Boolean {
        val visible = visibleVoiceCard() ?: return false
        if (visible.turnId != turnId || visible.cardId != expectedCardId) return false
        if (uptimeMs() - visible.shownAtMs < PERMISSION_ARM_MS) return false
        cancel(turnId)
        return true
    }

    private companion object {
        const val SPEECH_CHANNEL_LIMIT = 8
    }
}
