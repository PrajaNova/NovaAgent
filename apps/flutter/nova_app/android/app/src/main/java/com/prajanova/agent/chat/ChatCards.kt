package com.prajanova.agent.chat

import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.Skill
import com.prajanova.agent.core.Source
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.PreparedStep
import com.prajanova.agent.platform.attach.Attachment
import com.prajanova.agent.voice.MdBlockList
import uniffi.nova_ffi.ReplyStats

/** Result card shown in the agent chat thread above the bar. */
sealed interface AgentCard {
    /** [canStop]: the model is still at it; false while a phone action runs. */
    data class Working(val label: String, val canStop: Boolean = false) : AgentCard
    data class Answer(
        val text: String,
        val source: Source,
        val input: String,
        val moreOnScreen: Boolean = false,
    ) : AgentCard
    data class Done(val text: String, val collapsed: Boolean = false) : AgentCard
    data class Status(val text: String) : AgentCard
    data class Confirm(
        val lines: List<String>,
        val steps: List<PreparedStep.Ready>,
        val cancelPrimary: Boolean = false,
        val voiceConfirmable: Boolean = !cancelPrimary,
        val id: Long = 0L,
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
        val title: String = "Confirm",
        /** The tool call this card approves, when it is one call: the UI's verb, target and Always allow come from it. */
        val call: ToolCall? = null,
        /** Set only when nova-policy lets this exact call be saved with ✓✓ always allow: the entry's label. */
        val alwaysLabel: String? = null,
    ) : AgentCard
    data class ChooseContact(
        val call: ToolCall,
        val options: List<ContactOption>,
        val ready: List<PreparedStep.Ready> = emptyList(),
        val remaining: List<PreparedStep> = emptyList(),
        val input: String = "",
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
        /** Carried to the Confirm card after the pick: an always-tap action stays tap-only. */
        val cancelPrimary: Boolean = false,
        /** Card number, so a stale tap from the UI can't pick on a newer card. */
        val id: Long = 0L,
    ) : AgentCard
    data class NeedsPermission(
        val permission: String,
        val message: String,
        val input: String,
        val requestSeq: Long = 0L,
        /** [permissionClockMs] when shown standalone; taps count from [PERMISSION_ARM_MS] later. */
        val shownAtMs: Long = 0L,
    ) : AgentCard
    data class Fallback(val message: String, val input: String) : AgentCard

    /** A streamed phone-brain turn; built up from [com.prajanova.agent.core.TurnEvent]s. */
    data class Stream(
        val input: String,
        val text: String = "",
        /** Parsed markdown blocks for [text]; published with [text] at <= 10 Hz and on Done/Failed/Stop. */
        val blocks: MdBlockList = MdBlockList(),
        /** File cards found by tools or detected in the final reply. */
        val media: List<ChatMedia> = emptyList(),
        /** Active tool card waiting for user action (Confirm / ChooseContact / NeedsPermission). */
        val toolCard: AgentCard? = null,
        /** [permissionClockMs] when [toolCard] became visible; taps count from [PERMISSION_ARM_MS] later. */
        val toolCardShownAtMs: Long = 0L,
        /** Additional tool requests queued behind [toolCard]. */
        val queuedTools: Int = 0,
        val status: String? = null,
        val failed: Failure? = null,
        val running: Boolean = true,
        val moreOnScreen: Boolean = false,
        val tainted: Boolean = false,
        val fromFile: Boolean = false,
        val stats: ReplyStats? = null,
        val skillId: String? = null,
        /** The Undo button for the turn's last action that has a safe inverse (nova-policy `undo_for`). */
        val undo: Undo? = null,
        /** "What did I miss": the notifications the turn read, grouped ([com.prajanova.agent.host.apptools.notifications.Digest]). */
        val digest: List<com.prajanova.agent.host.apptools.notifications.DigestSection> = emptyList(),
    ) : AgentCard {
        data class Failure(val message: String, val retryable: Boolean, val action: TurnAction? = null)

        data class Undo(val label: String, val call: ToolCall)

        /** A running turn waits on the owner. */
        val awaitingAnswer: Boolean
            get() = running && toolCard != null
    }
}

/** Taps on a tool card are ignored this long after the card appears or changes. */
/** Item in the home agent chat thread. */
sealed interface ThreadItem {
    val turnId: Long
    /** [attachment]: the name of the file this message brought, if any. */
    data class UserMsg(
        override val turnId: Long,
        val text: String,
        val attachment: String? = null,
        val thinking: String? = null,
    ) : ThreadItem
    data class AgentItem(override val turnId: Long, val card: AgentCard) : ThreadItem
}

data class HomeUiState(
    val query: String = "",
    /** The home agent bar has focus (keyboard up). */
    val composerOpen: Boolean = false,
    val chatId: String? = null,
    val chatBrain: String = com.prajanova.agent.core.ChatStore.BRAIN_PHONE,
    val chatSkill: Skill? = null,
    val thread: List<ThreadItem> = emptyList(),
    /** The latest agent item in [thread], if any. */
    val card: AgentCard? = null,
    /** Turn ID of the single actionable pending card, if any. */
    val actionableTurnId: Long? = null,
    val settings: LauncherSettings = LauncherSettings(),
    /** Some running turn shows a tool card waiting for a tap: the thread stops following the bottom. */
    val toolCardPending: Boolean = false,
    /** True once [SettingsRepository.settings] has emitted the persisted settings. */
    val settingsLoaded: Boolean = false,
    /** The phone brain's model isn't downloaded: the "Download the phone brain" chip. */
    val phoneBrainNudge: Boolean = false,
    /** The file questions are answered from, until it's removed or the chat ends. */
    val attachment: Attachment? = null,
    /** [attachment] hasn't been sent with a message yet. */
    val attachmentIsNew: Boolean = false,
    /** A picked file is being copied. */
    val attaching: Boolean = false,
    /** Why the last file couldn't be attached. */
    val attachError: String? = null,
)
