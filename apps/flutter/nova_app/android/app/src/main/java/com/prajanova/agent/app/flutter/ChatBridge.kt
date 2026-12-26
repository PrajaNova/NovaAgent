package com.prajanova.agent.app.flutter

import android.Manifest
import com.prajanova.agent.app.AppGraph
import com.prajanova.agent.app.flutter.NovaHostChannel.Companion.offMain
import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ChatViewModel
import com.prajanova.agent.chat.openManageAllFiles
import com.prajanova.agent.core.ChatStore
import com.prajanova.agent.core.TurnAction
import com.prajanova.agent.host.apptools.notifications.NOTIFICATION_ACCESS_PERMISSION
import com.prajanova.agent.host.phone.ACCESSIBILITY_PERMISSION
import com.prajanova.agent.host.phone.ContactOption
import com.prajanova.agent.host.phone.DND_ACCESS_GRANT
import com.prajanova.agent.host.phone.SHIZUKU_PERMISSION
import com.prajanova.agent.host.phone.WRITE_SETTINGS_GRANT
import com.prajanova.agent.settings.openAccessibilitySettings
import com.prajanova.agent.settings.openDndAccessSettings
import com.prajanova.agent.settings.openNotificationListenerSettings
import com.prajanova.agent.settings.openWriteSettings
import com.prajanova.agent.voice.permissionClockMs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** `chat.*`, `allowList.*`, `attach.*` and `settings.dismissTalkHint`, over the one shared [ChatViewModel]. */
internal class ChatBridge(
    private val env: HostEnv,
    private val vm: () -> ChatViewModel = { AppGraph.chatViewModel },
    private val allow: () -> AlwaysAllowStore = { AppGraph.alwaysAllow },
    private val uptimeMs: () -> Long = ::permissionClockMs,
) : HostBridge {

    override val methods: Map<String, HostMethod> = mapOf(
        "chat.setQuery" to { a -> vm().onQueryChange(a.strOrNull("text").orEmpty()); null },
        "chat.submit" to { a ->
            val text = a.strOrNull("text") ?: vm().state.value.query
            mapOf("turnId" to vm().submitText(text))
        },
        "chat.stop" to { a -> vm().onCancelCard(a.long("turnId")); null },
        "chat.cancelCard" to { a -> vm().onCancelCard(a.long("turnId")); null },
        "chat.confirm" to { a -> confirm(a) },
        "chat.pickContact" to { a -> pickContact(a); null },
        "chat.requestPermission" to { a -> requestPermission(a); null },
        "chat.retry" to { a -> vm().onRetry(a.long("turnId")); null },
        "chat.undo" to { a ->
            if (!vm().undo(a.long("turnId"))) throw HostException("refused", "Nothing to undo")
            null
        },
        "chat.failureAction" to { a ->
            val action = runCatching { TurnAction.valueOf(a.str("action")) }.getOrNull()
                ?: throw HostException("badArgs", "Unknown action")
            vm().onFailureAction(action)
            null
        },
        "chat.setBrain" to { a ->
            vm().setChatBrain(if (a.str("brain") == "hosted") ChatStore.BRAIN_HOSTED else ChatStore.BRAIN_PHONE)
            null
        },
        "chat.setSkill" to { a ->
            vm().setChatSkill(a.strOrNull("skillId"))
            null
        },
        "chat.new" to { _ ->
            AppGraph.voiceControllerIfCreated()?.stop()
            vm().closeThread()
            null
        },
        "chat.open" to { a ->
            val id = a.str("chatId")
            if (id != vm().liveChatId()) AppGraph.voiceControllerIfCreated()?.stop()
            vm().openChat(id)
            null
        },
        "chat.delete" to { a ->
            val id = a.strOrNull("chatId")
            if (id == null || id == vm().liveChatId()) vm().deleteChat() else AppGraph.chats.delete(id)
            null
        },
        "chat.search" to { a -> vm().searchChats(a.strOrNull("q").orEmpty()).map(HostCodec::chatEntry) },
        "chat.rename" to { a ->
            val id = a.strOrNull("chatId") ?: vm().liveChatId() ?: throw HostException("badArgs", "No chat to rename")
            val title = a.str("title").replace(Regex("\\s+"), " ").trim().take(80)
            if (title.isEmpty()) throw HostException("badArgs", "Enter a name")
            if (!AppGraph.chats.rename(id, title)) throw HostException("notFound", "That chat isn't saved yet")
            null
        },
        "settings.dismissTalkHint" to { _ -> vm().dismissTalkHint(); null },
        "allowList.list" to { _ ->
            allow().list().map { mapOf("key" to it.key, "tool" to it.tool, "target" to it.target, "label" to it.label) }
        },
        "allowList.remove" to { a -> allow().remove(a.str("key")); null },
        "attach.pick" to { a ->
            val activity = env.requireActivity()
            val picked = when (a.str("source")) {
                "photo" -> activity.pickPhoto()
                "file" -> activity.pickFile()
                "camera" -> activity.takePicture()
                else -> throw HostException("badArgs", "Unknown source")
            }
            mapOf("picked" to picked)
        },
        "attach.remove" to { _ -> vm().removeAttachment(); null },
        "attach.summarise" to { _ -> vm().summariseAttachment(); null },
    )

    override val topics: Map<String, HostTopic> = mapOf(
        "chat.state" to { _ -> chatState() },
        "chat.inputReset" to { _ -> vm().inputResets.map { mapOf("seq" to it.toLong()) } },
        "chat.list" to { _ -> vm().chats.map { list -> list.map(HostCodec::chatEntry) } },
        "nav.openModels" to { _ -> vm().openPhoneBrainSettings.map { emptyMap<String, Any?>() } },
    )

    /** Full state first, then `{order, upserts}`; each watch has its own diff and step memory. */
    private fun chatState(): Flow<Any?> = flow {
        val tracker = StepTracker()
        val diff = ChatDiff(tracker::steps)
        val showStats = AppGraph.settingsRepository.settings.map { it.replyStats }.distinctUntilChanged()
        combine(vm().state, showStats, ::Pair).collect { (s, stats) ->
            tracker.observe(s)
            emit(diff.next(s, stats))
        }
    }.offMain()

    private fun refuse(r: CardGuard.Refusal): HostMap = mapOf("accepted" to false, "reason" to r.name)

    /** A tap on ✓ once or ✓✓ always. "always" saves the exact call first (when nova-policy allows), then runs it once. */
    private fun confirm(a: HostArgs): HostMap {
        val turnId = a.long("turnId")
        val (thread, actionable) = vm().liveThread()
        CardGuard.check(thread, actionable, turnId, a.str("cardId"), CardGuard.Kind.CONFIRM, uptimeMs())?.let { return refuse(it) }
        val card = CardGuard.visibleCard(thread, turnId) as? AgentCard.Confirm
        var saved = false
        if (a.strOrNull("choice") == "always") {
            // nova-policy decides what may be saved (never deletes); a call it refuses just runs once.
            card?.call?.let { saved = allow().add(it) }
        }
        vm().onConfirm(turnId)
        return mapOf("accepted" to true, "saved" to saved)
    }

    private fun pickContact(a: HostArgs) {
        val turnId = a.long("turnId")
        val (thread, actionable) = vm().liveThread()
        CardGuard.check(thread, actionable, turnId, a.strOrNull("cardId"), CardGuard.Kind.CONTACT, uptimeMs())?.let {
            throw HostException("refused", it.name)
        }
        val o = a.map("option")
        vm().onPickContact(turnId, ContactOption(o.str("name"), o.str("number"), o.strOrNull("label").orEmpty()))
    }

    /** The card's Allow: a runtime dialog, or the Settings page for special access (the card then ends; ask again). */
    private fun requestPermission(a: HostArgs) {
        val turnId = a.long("turnId")
        val permission = a.str("permission")
        val (thread, actionable) = vm().liveThread()
        CardGuard.check(thread, actionable, turnId, a.strOrNull("cardId"), CardGuard.Kind.PERMISSION, uptimeMs())?.let {
            throw HostException("refused", it.name)
        }
        val card = CardGuard.visibleCard(thread, turnId) as? AgentCard.NeedsPermission
        if (card?.permission != permission) throw HostException("refused", "STALE_CARD")
        val activity = env.requireActivity()
        val ctx = activity.activity
        val model = vm()
        when (permission) {
            SHIZUKU_PERMISSION -> AppGraph.shizuku.requestPermission { granted -> model.onPermissionResult(turnId, granted) }
            Manifest.permission.MANAGE_EXTERNAL_STORAGE -> {
                openManageAllFiles(ctx)
                model.onPermissionResult(turnId, false)
            }
            ACCESSIBILITY_PERMISSION -> {
                openAccessibilitySettings(ctx)
                model.onPermissionResult(turnId, false)
            }
            NOTIFICATION_ACCESS_PERMISSION -> {
                openNotificationListenerSettings(ctx)
                model.onPermissionResult(turnId, false)
            }
            WRITE_SETTINGS_GRANT -> {
                openWriteSettings(ctx)
                model.onPermissionResult(turnId, false)
            }
            DND_ACCESS_GRANT -> {
                openDndAccessSettings(ctx)
                model.onPermissionResult(turnId, false)
            }
            else -> activity.requestTurnPermission(turnId, permission)
        }
    }
}
