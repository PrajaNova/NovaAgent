package com.prajanova.agent.app.flutter

import com.prajanova.agent.chat.AgentCard
import com.prajanova.agent.chat.ChatMedia
import com.prajanova.agent.chat.HomeUiState
import com.prajanova.agent.chat.ThreadItem
import com.prajanova.agent.core.ChatEntity
import com.prajanova.agent.core.HfCatalogEntry
import com.prajanova.agent.core.HfCatalogState
import com.prajanova.agent.core.LauncherSettings
import com.prajanova.agent.core.LlmModel
import com.prajanova.agent.core.Memory
import com.prajanova.agent.core.ModelRow
import com.prajanova.agent.core.ModelRowUi
import com.prajanova.agent.core.PhoneBrainPrompt
import com.prajanova.agent.core.ScheduledTask
import com.prajanova.agent.core.SlotState
import com.prajanova.agent.core.ToolCall
import com.prajanova.agent.voice.models.ModelState
import com.prajanova.agent.voice.models.PackError
import com.prajanova.agent.voice.models.PackState
import uniffi.nova_ffi.ReplyStats

/** One host value as StandardMessageCodec sends it: maps, lists, String, Long, Double, Boolean, null. */
internal typealias HostMap = Map<String, Any?>

/** A step of a streamed turn as the UI shows it. */
internal data class StepUi(val label: String, val state: String) {
    fun encode(): HostMap = mapOf("label" to label, "state" to state)
}

/** How a confirm card names its action: "[verb] once", the thing it acts on, and whether it deletes. */
internal data class ConfirmLabel(val verb: String, val target: String?, val danger: Boolean)

/**
 * Pure encoders from native state to NovaHost maps (apps/flutter/SPEC.md "Payloads"). No Android calls, so the
 * shapes are unit-tested on the JVM.
 */
internal object HostCodec {

    // ---- Chat ----

    /** The key of one thread item: "user:<turnId>" or "agent:<turnId>". Stable while the item lives. */
    fun itemKey(item: ThreadItem): String = when (item) {
        is ThreadItem.UserMsg -> "user:${item.turnId}"
        is ThreadItem.AgentItem -> "agent:${item.turnId}"
    }

    /** Every [ChatState] field except the items. */
    fun chatHeader(s: HomeUiState): MutableMap<String, Any?> = mutableMapOf(
        "chatId" to s.chatId,
        "chatBrain" to s.chatBrain,
        "skill" to s.chatSkill?.let {
            mapOf("id" to it.id, "name" to it.name, "hint" to it.hint)
        },
        "actionableTurnId" to s.actionableTurnId,
        "toolCardPending" to s.toolCardPending,
        "phoneBrainNudge" to s.phoneBrainNudge,
        "query" to s.query,
        "attaching" to s.attaching,
        "attachError" to s.attachError,
        "attachment" to s.attachment?.let {
            mapOf("name" to it.name, "kind" to it.kind.name, "pages" to it.pages?.toLong(), "label" to it.label)
        },
        "attachmentIsNew" to s.attachmentIsNew,
    )

    /** The whole state, items included. [steps] gives each running turn's steps; [showStats] is Settings "reply stats". */
    fun chatState(s: HomeUiState, steps: (Long) -> List<StepUi> = { emptyList() }, showStats: Boolean = true): HostMap =
        chatHeader(s).apply { put("items", s.thread.map { item(it, steps, showStats) }) }

    fun item(item: ThreadItem, steps: (Long) -> List<StepUi> = { emptyList() }, showStats: Boolean = true): HostMap = when (item) {
        is ThreadItem.UserMsg -> mapOf(
            "type" to "user",
            "key" to itemKey(item),
            "turnId" to item.turnId,
            "text" to item.text,
            "attachment" to item.attachment,
        )
        is ThreadItem.AgentItem -> mapOf(
            "type" to "agent",
            "key" to itemKey(item),
            "turnId" to item.turnId,
            "card" to card(item.turnId, item.card, steps(item.turnId), showStats = showStats),
        )
    }

    /**
     * One card. A stream's tool card gets the stream's [AgentCard.Stream.toolCardShownAtMs] as its own shownAtMs, and
     * every actionable card gets the `id` that [CardGuard] checks.
     */
    fun card(
        turnId: Long,
        c: AgentCard,
        steps: List<StepUi> = emptyList(),
        inStream: Boolean = false,
        streamShownAt: Long = 0L,
        showStats: Boolean = true,
    ): HostMap = when (c) {
        is AgentCard.Working -> mapOf("type" to "working", "label" to c.label, "canStop" to c.canStop)
        is AgentCard.Answer -> mapOf("type" to "answer", "text" to c.text, "input" to c.input, "moreOnScreen" to c.moreOnScreen)
        is AgentCard.Done -> mapOf("type" to "done", "text" to c.text, "collapsed" to c.collapsed)
        is AgentCard.Status -> mapOf("type" to "status", "text" to c.text)
        is AgentCard.Fallback -> mapOf("type" to "fallback", "message" to c.message, "input" to c.input)
        is AgentCard.Confirm -> {
            val label = confirmLabel(c.call)
            mapOf(
                "type" to "confirm",
                "id" to CardGuard.cardId(turnId, c, inStream),
                "title" to c.title,
                "lines" to c.lines,
                "verb" to label.verb,
                "target" to label.target,
                "alwaysLabel" to c.alwaysLabel,
                "danger" to label.danger,
                "cancelPrimary" to c.cancelPrimary,
                "voiceConfirmable" to c.voiceConfirmable,
                "shownAtMs" to if (inStream) streamShownAt else c.shownAtMs,
            )
        }
        is AgentCard.ChooseContact -> mapOf(
            "type" to "chooseContact",
            "id" to CardGuard.cardId(turnId, c, inStream),
            "options" to c.options.map { mapOf("name" to it.name, "number" to it.number, "label" to it.label) },
            "shownAtMs" to if (inStream) streamShownAt else c.shownAtMs,
            "cancelPrimary" to c.cancelPrimary,
        )
        is AgentCard.NeedsPermission -> mapOf(
            "type" to "needsPermission",
            "id" to CardGuard.cardId(turnId, c, inStream),
            "permission" to c.permission,
            "message" to c.message,
            "requestSeq" to c.requestSeq,
            "shownAtMs" to if (inStream) streamShownAt else c.shownAtMs,
        )
        is AgentCard.Stream -> mapOf(
            "type" to "stream",
            "input" to c.input,
            "text" to c.text,
            "status" to c.status,
            "running" to c.running,
            "tainted" to c.tainted,
            "fromFile" to c.fromFile,
            "moreOnScreen" to c.moreOnScreen,
            "queuedTools" to c.queuedTools.toLong(),
            "steps" to steps.map { it.encode() },
            "toolCard" to c.toolCard?.let { card(turnId, it, inStream = true, streamShownAt = c.toolCardShownAtMs) },
            "toolCardShownAtMs" to c.toolCardShownAtMs,
            "failed" to c.failed?.let {
                mapOf("message" to it.message, "retryable" to it.retryable, "action" to it.action?.name)
            },
            "media" to c.media.map { m ->
                when (m) {
                    is ChatMedia.File -> mapOf(
                        "name" to m.model.name,
                        "sizeLabel" to m.model.sizeLabel,
                        "mime" to m.model.mime,
                        "path" to m.model.path,
                    )
                }
            },
            "stats" to if (showStats) c.stats?.let(::stats) else null,
            "skillId" to c.skillId,
            "undo" to if (c.running) null else c.undo?.let { mapOf("label" to it.label) },
            "digest" to c.digest.map(::digestSection),
        )
    }

    fun digestSection(d: com.prajanova.agent.host.apptools.notifications.DigestSection): HostMap = mapOf(
        "kind" to d.kind,
        "title" to d.title,
        "items" to d.items.map { i ->
            buildMap {
                put("title", i.title)
                put("text", i.text)
                i.replyTo?.let { put("replyTo", it) }
            }
        },
    )

    fun stats(s: ReplyStats): HostMap = mapOf(
        "rounds" to s.rounds.toLong(),
        "promptTokens" to s.promptTokens.toLong(),
        "reusedTokens" to s.reusedTokens.toLong(),
        "outTokens" to s.outTokens.toLong(),
        "prefillMs" to s.prefillMs.toLong(),
        "decodeMs" to s.decodeMs.toLong(),
    )

    /**
     * The verb, target and danger of the action a confirm card approves, from its tool call. Deletes are dangerous:
     * the UI never offers Always allow for them.
     */
    fun confirmLabel(call: ToolCall?): ConfirmLabel {
        if (call == null) return ConfirmLabel("Allow", null, danger = false)
        val action = call.args["action"].orEmpty()
        val key = if (action.isEmpty()) call.tool else "${call.tool}.$action"
        val danger = call.tool.startsWith("delete") || call.tool == "forget" || action == "delete"
        val verb = when {
            danger && call.tool == "forget" -> "Forget"
            danger -> "Delete"
            call.tool == "navigate" || call.tool == "compare_routes" -> "Open directions"
            call.tool == "use_app" || call.tool == "screen_confirm" -> "Tap"
            call.tool == "phone_call" -> "Call"
            call.tool == "toggle" -> "Switch"
            call.tool == "schedule_task" -> "Save rule"
            call.tool == "change_rule" -> "Change rule"
            call.tool == "youtube" -> "Play"
            call.tool == "message" || call.tool == "send_email" || call.tool == "notifications" ||
                key.startsWith("whatsapp") || key == "notifications.reply" -> "Send"
            else -> "Allow"
        }
        val target = TARGET_KEYS.firstNotNullOfOrNull { k -> call.args[k]?.trim()?.takeIf { it.isNotEmpty() } }
        return ConfirmLabel(verb, target, danger)
    }

    private val TARGET_KEYS = listOf("who", "to", "contact", "name", "rule", "app", "button", "number", "destination", "setting", "title", "path", "query")

    /** `snippet` only on search results that matched a message. */
    fun chatEntry(c: ChatEntity): HostMap = buildMap {
        put("id", c.id)
        put("title", c.title)
        put("updatedAt", c.updatedAt)
        put("brain", c.brain)
        c.snippet?.let { put("snippet", it) }
    }

    // ---- Settings ----

    fun settings(s: LauncherSettings): HostMap = mapOf(
        "theme" to s.theme.name,
        "fontScale" to s.fontScale.name,
        "backgroundUri" to s.backgroundUri,
        "voiceReply" to s.voiceReply,
        "voiceHandsFree" to s.voiceHandsFree,
        "voiceSpeakerId" to s.voiceSpeakerId.toLong(),
        "voiceSpeed" to s.voiceSpeed.toDouble(),
        "voicePacing" to s.voicePacing,
        "voiceListenSensitivity" to s.voiceListenSensitivity,
        "voiceNoiseReduction" to s.voiceNoiseReduction,
        "wakeWord" to s.wakeWord,
        "wakeScreenOff" to s.wakeScreenOff,
        "talkHintShown" to s.talkHintShown,
        "onboardingDone" to s.onboardingDone,
        "hostedUrl" to s.hostedUrl,
        "hostedModel" to s.hostedModel,
        "voiceBubble" to s.voiceBubble,
        "keepModelLoaded" to s.keepModelLoaded,
        "replyStats" to s.replyStats,
        "hostedTypedChats" to s.hostedTypedChats,
    )

    /** `hosted.test`: `{ok:true}` or `{ok:false, error}`. */
    fun hostedTest(r: uniffi.nova_ffi.FfiHostedTest): HostMap = when (r) {
        is uniffi.nova_ffi.FfiHostedTest.Ok -> mapOf("ok" to true)
        is uniffi.nova_ffi.FfiHostedTest.Failed -> mapOf("ok" to false, "error" to r.message)
    }

    // ---- Models ----

    fun model(m: LlmModel): HostMap = mapOf(
        "id" to m.id,
        "name" to m.name,
        "url" to m.url,
        "sizeBytes" to m.sizeBytes,
        "builtIn" to m.builtIn,
        "minTotalRamGb" to m.minTotalRamGb?.toLong(),
        "maxContextTokens" to m.maxContextTokens?.toLong(),
        "summary" to m.summary,
        "vision" to m.vision,
        "tools" to m.tools,
        "architecture" to m.architecture,
        "parameterCount" to m.parameterCount,
    )

    fun row(r: ModelRowUi): HostMap = mapOf(
        "model" to model(r.model),
        "row" to when (val row = r.row) {
            ModelRow.NotDownloaded -> mapOf("state" to "NotDownloaded")
            is ModelRow.Downloading -> mapOf("state" to "Downloading", "percent" to row.percent.toLong())
            ModelRow.Ready -> mapOf("state" to "Ready")
            is ModelRow.Error -> mapOf("state" to "Error", "message" to row.message)
        },
        "active" to r.active,
        "maybeTooBig" to r.maybeTooBig,
        "hasToken" to r.hasToken,
        "memoryNeedBytes" to r.memoryNeedBytes,
        "downloadedBytes" to r.downloadedBytes,
        "totalBytes" to r.totalBytes,
    )

    fun slot(s: SlotState?, status: String): HostMap = when (s) {
        null, SlotState.Unloaded -> mapOf("state" to "Unloaded", "status" to status)
        SlotState.Loading -> mapOf("state" to "Loading", "status" to status)
        is SlotState.Ready -> mapOf("state" to "Ready", "backend" to s.backend, "status" to status)
        is SlotState.Failed -> mapOf("state" to "Failed", "error" to (s.error.message ?: s.error.toString()), "status" to status)
    }

    fun prompt(p: PhoneBrainPrompt?): HostMap? = when (p) {
        null -> null
        PhoneBrainPrompt.LowSpace -> mapOf("kind" to "LowSpace")
        is PhoneBrainPrompt.MaybeTooBig -> mapOf("kind" to "MaybeTooBig", "id" to p.id)
        is PhoneBrainPrompt.MeteredWarning -> mapOf("kind" to "MeteredWarning", "id" to p.id)
        is PhoneBrainPrompt.ConfirmRemove -> mapOf("kind" to "ConfirmRemove", "id" to p.id)
    }

    fun hfEntry(e: HfCatalogEntry): HostMap = mapOf(
        "id" to e.id,
        "name" to e.name,
        "sha" to e.sha,
        "fileName" to e.fileName,
        "downloadUrl" to e.downloadUrl,
        "downloads" to e.downloads,
        "likes" to e.likes,
        "lastModified" to e.lastModified,
        "tags" to e.tags,
        "vision" to e.vision,
        "audioInput" to e.audioInput,
        "reasoning" to e.reasoning,
        "tools" to e.tools,
        "longContext" to e.longContext,
        "moe" to e.moe,
        "quantization" to e.quantization,
        "contextWindow" to e.contextWindow?.toLong(),
        "languages" to e.languages,
        "needsSignIn" to e.needsSignIn,
        "sizeBytes" to e.sizeBytes,
        "sha256" to e.sha256,
        "tested" to e.tested,
        "files" to e.files,
        "defaultFileName" to e.defaultFileName,
        "fileSizes" to e.fileSizes,
        "architecture" to e.architecture,
        "parameterCount" to e.parameterCount,
        "recommendedFileName" to e.recommendedFileName,
    )

    fun hfState(s: HfCatalogState): HostMap = mapOf(
        "entries" to s.entries.map(::hfEntry),
        "loading" to s.loading,
        "loadingMore" to s.loadingMore,
        "error" to s.error,
        "query" to mapOf(
            "text" to s.query.text,
            "sort" to s.query.sort.name,
            "author" to s.query.author,
            "maxParameters" to s.query.maxParameters,
            "recommendedOnly" to s.query.recommendedOnly,
        ),
        "nextCursor" to s.nextCursor,
    )

    // ---- Voice ----

    fun pack(p: PackState?): HostMap = when (p) {
        null, PackState.Missing -> mapOf("state" to "Missing")
        PackState.UpdateAvailable -> mapOf("state" to "UpdateAvailable")
        is PackState.Downloading -> mapOf("state" to "Downloading", "bytes" to p.bytes, "total" to p.total)
        PackState.Ready -> mapOf("state" to "Ready")
        is PackState.Failed -> mapOf(
            "state" to "Failed",
            "error" to when (val e = p.reason) {
                is PackError.NoSpace -> "NoSpace:${e.neededMb}"
                PackError.NoConnection -> "NoConnection"
                PackError.DownloadFailed -> "DownloadFailed"
            },
            "message" to p.reason.userMessage(),
        )
    }

    /** [knownTotal]: the catalog's download size, sent as `total` while the model is Missing. */
    fun voiceModel(id: String, s: ModelState?, knownTotal: Long? = null): HostMap = when (s) {
        null, ModelState.Missing -> mapOf("id" to id, "state" to "Missing", "total" to knownTotal)
        is ModelState.Downloading -> mapOf("id" to id, "state" to "Downloading", "bytes" to s.bytes, "total" to s.total)
        ModelState.Extracting -> mapOf("id" to id, "state" to "Extracting")
        is ModelState.Ready -> mapOf("id" to id, "state" to "Ready")
        is ModelState.Failed -> mapOf("id" to id, "state" to "Failed", "reason" to s.reason, "retryable" to s.retryable)
    }

    // ---- Memory and rules ----

    fun memory(m: Memory): HostMap = mapOf("key" to m.key, "text" to m.text, "updatedAt" to m.updatedAt)

    fun task(
        t: ScheduledTask,
        describe: String = t.describe,
        actionKey: String? = t.actionKey,
        nextRunMs: Long? = null,
    ): HostMap = mapOf(
        "id" to t.id,
        "request" to t.request,
        "time" to t.time,
        "days" to t.days,
        "enabled" to t.enabled,
        "trigger" to t.trigger,
        "contact" to t.contact,
        "app" to t.app,
        "windowFrom" to t.windowFrom,
        "windowTo" to t.windowTo,
        "action" to t.action,
        "text" to t.text,
        "note" to t.note,
        "deliver" to t.deliver,
        "mode" to t.mode,
        "lastRunMs" to t.lastRunMs,
        "lastResult" to t.lastResult,
        "name" to t.name,
        "describe" to describe,
        "whenText" to t.whenText,
        "actionKey" to actionKey,
        "nextRunMs" to nextRunMs,
    )

    /** A [task] map from Dart back to a [ScheduledTask]; missing fields take the defaults. */
    fun taskFrom(m: Map<*, *>): ScheduledTask = ScheduledTask(
        id = (m["id"] as? Number)?.toLong() ?: 0L,
        request = m["request"] as? String ?: "",
        time = m["time"] as? String ?: "",
        days = m["days"] as? String ?: "",
        enabled = m["enabled"] as? Boolean ?: true,
        trigger = m["trigger"] as? String ?: "time",
        contact = m["contact"] as? String ?: "",
        app = m["app"] as? String ?: "",
        windowFrom = m["windowFrom"] as? String ?: "",
        windowTo = m["windowTo"] as? String ?: "",
        action = m["action"] as? String ?: "agent",
        text = m["text"] as? String ?: "",
        note = m["note"] as? String ?: "",
        deliver = m["deliver"] as? String ?: "notify",
        mode = m["mode"] as? String ?: "auto",
        lastRunMs = (m["lastRunMs"] as? Number)?.toLong() ?: 0L,
        lastResult = m["lastResult"] as? String ?: "",
        name = (m["name"] as? String)?.trim().orEmpty(),
    )
}
