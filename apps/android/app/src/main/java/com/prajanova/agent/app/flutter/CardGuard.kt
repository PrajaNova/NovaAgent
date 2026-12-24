package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.HomeUiState
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.voice.PERMISSION_ARM_MS

/**
 * The native half of the confirm-card tap guard (SPEC "Safety rules that move layers"). Dart arms its buttons
 * itself; this checks again that a tap names the card the turn shows now ([cardId]) and that the card has been on
 * screen for [PERMISSION_ARM_MS] ([shownAtMs], re-stamped on resume), so a stale tap can't approve another card.
 */
internal object CardGuard {
    enum class Kind { CONFIRM, CONTACT, PERMISSION }

    data class Visible(val turnId: Long, val cardId: String, val kind: Kind, val shownAtMs: Long)

    /** Why a tap was refused; null when it may go through. */
    enum class Refusal { NOT_ACTIONABLE, STALE_CARD, WRONG_KIND, NOT_ARMED }

    fun cardId(turnId: Long, card: AgentCard, inStream: Boolean): String {
        val prefix = if (inStream) "stream-" else ""
        return when (card) {
            is AgentCard.Confirm -> "${prefix}confirm:$turnId:${card.id}"
            is AgentCard.ChooseContact -> "${prefix}contact:$turnId:${card.id}"
            is AgentCard.NeedsPermission -> "${prefix}perm-req:$turnId:${card.requestSeq}"
            else -> "${prefix}card:$turnId"
        }
    }

    /** The card that takes taps in [turnId] now, if that turn is the actionable one. */
    fun visible(state: HomeUiState, turnId: Long): Visible? = visible(state.thread, state.actionableTurnId, turnId)

    fun visible(thread: List<ThreadItem>, actionableTurnId: Long?, turnId: Long): Visible? {
        if (actionableTurnId != turnId) return null
        val card = (thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == turnId } as? ThreadItem.AgentItem)?.card
            ?: return null
        return when (card) {
            is AgentCard.Confirm -> Visible(turnId, cardId(turnId, card, false), Kind.CONFIRM, card.shownAtMs)
            is AgentCard.ChooseContact -> Visible(turnId, cardId(turnId, card, false), Kind.CONTACT, card.shownAtMs)
            is AgentCard.NeedsPermission -> Visible(turnId, cardId(turnId, card, false), Kind.PERMISSION, card.shownAtMs)
            is AgentCard.Stream -> {
                if (!card.running) return null
                val tool = card.toolCard ?: return null
                val kind = when (tool) {
                    is AgentCard.Confirm -> Kind.CONFIRM
                    is AgentCard.ChooseContact -> Kind.CONTACT
                    is AgentCard.NeedsPermission -> Kind.PERMISSION
                    else -> return null
                }
                Visible(turnId, cardId(turnId, tool, true), kind, card.toolCardShownAtMs)
            }
            else -> null
        }
    }

    fun check(state: HomeUiState, turnId: Long, cardId: String?, kind: Kind, nowMs: Long): Refusal? =
        check(state.thread, state.actionableTurnId, turnId, cardId, kind, nowMs)

    fun check(
        thread: List<ThreadItem>,
        actionableTurnId: Long?,
        turnId: Long,
        cardId: String?,
        kind: Kind,
        nowMs: Long,
    ): Refusal? {
        val v = visible(thread, actionableTurnId, turnId) ?: return Refusal.NOT_ACTIONABLE
        if (cardId != null && v.cardId != cardId) return Refusal.STALE_CARD
        if (v.kind != kind) return Refusal.WRONG_KIND
        if (nowMs - v.shownAtMs < PERMISSION_ARM_MS) return Refusal.NOT_ARMED
        return null
    }

    /** The visible card itself (unwrapped from its stream), for reading its call. */
    fun visibleCard(thread: List<ThreadItem>, turnId: Long): AgentCard? {
        val card = (thread.lastOrNull { it is ThreadItem.AgentItem && it.turnId == turnId } as? ThreadItem.AgentItem)?.card
        return if (card is AgentCard.Stream) card.toolCard else card
    }
}
