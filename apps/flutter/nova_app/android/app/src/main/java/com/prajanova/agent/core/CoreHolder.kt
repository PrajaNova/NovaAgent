package com.prajanova.agent.core

import com.prajanova.agent.host.apptools.notifications.NoticeView
import com.prajanova.agent.platform.apps.AppEntry
import com.prajanova.agent.platform.apps.AppMatch
import uniffi.nova_ffi.AppSearchItem
import uniffi.nova_ffi.Core
import uniffi.nova_ffi.Decision
import uniffi.nova_ffi.NoticeItem
import uniffi.nova_ffi.RuleChangeResult
import uniffi.nova_ffi.RuleCheck
import uniffi.nova_ffi.RuleMatchResult
import uniffi.nova_ffi.TaskRecord
import uniffi.nova_ffi.TapRisk
import uniffi.nova_ffi.TurnContext
import uniffi.nova_ffi.TurnSource
import uniffi.nova_ffi.LlmRole as FfiLlmRole
import uniffi.nova_ffi.ParamSpec as FfiParamSpec
import uniffi.nova_ffi.ParamType as FfiParamType
import uniffi.nova_ffi.Skill as FfiSkill
import uniffi.nova_ffi.ToolCall as FfiToolCall
import uniffi.nova_ffi.ToolSpec as FfiToolSpec

object CoreHolder {
    private val core: Core by lazy { Core() }

    fun policyKey(tool: String, action: String? = null): String = core.policyKey(tool, action)

    fun decide(
        tool: String,
        tainted: Boolean = false,
        holdsAttachment: Boolean = false,
        source: TurnSource = TurnSource.BRAIN,
        frontApp: String? = null,
        targetApp: String? = null,
    ): Decision = core.decide(
        tool,
        TurnContext(
            tainted = tainted,
            holdsAttachment = holdsAttachment,
            source = source,
            frontApp = frontApp,
            targetApp = targetApp,
        ),
    )

    fun requiresConfirm(
        tool: String,
        tainted: Boolean = false,
        holdsAttachment: Boolean = false,
        source: TurnSource = TurnSource.BRAIN,
        frontApp: String? = null,
        targetApp: String? = null,
    ): Boolean = decide(tool, tainted, holdsAttachment, source, frontApp, targetApp) != Decision.RUN

    fun taintsTurn(tool: String): Boolean = core.taintsTurn(tool)

    /** True when ✓✓ always allow may be offered for this exact pending call (`nova-policy`). */
    fun canAlwaysAllow(call: ToolCall): Boolean = core.canAlwaysAllow(call.toFfi())

    /** nova-policy's Undo for a finished [call]: the button's words and the inverse call, or null. */
    fun undoFor(call: ToolCall): Pair<String, ToolCall>? = core.undoFor(call.toFfi())?.let { it.label to it.call.toKt() }

    /** The entry ✓✓ would save for [call], or null when it can't be saved. */
    fun allowEntry(call: ToolCall): uniffi.nova_ffi.AllowEntry? = core.allowEntry(call.toFfi())

    /** `decide` for a whole call with the saved ✓✓ keys: a saved call runs only in an untainted turn. */
    fun decideCall(
        call: ToolCall,
        allowList: List<String>,
        tainted: Boolean,
        source: TurnSource = TurnSource.BRAIN,
        targetApp: String? = null,
    ): Decision = core.decideCall(
        call.toFfi(),
        TurnContext(tainted = tainted, holdsAttachment = false, source = source, frontApp = null, targetApp = targetApp),
        allowList,
    )

    /** A fired rule's tool call: its own saved action and reads run, everything else is refused (`nova-policy`). */
    fun decideRuleStep(toolKey: String, savedActionKey: String?): Decision = core.decideRuleStep(toolKey, savedActionKey)

    /** A scheduled "Do a task" rule's tool call: rule-making tools are refused, everything else runs (`nova-policy`). */
    fun decideTaskRuleStep(toolKey: String): Decision = core.decideTaskRuleStep(toolKey)

    fun decideAskMeTap(toolKey: String, savedActionKey: String): Decision = core.decideAskMeTap(toolKey, savedActionKey)

    fun ruleFromArgs(args: Map<String, String>): RuleCheck = core.ruleFromArgs(args)

    fun describeRule(record: TaskRecord): String = core.describeRule(record)

    fun ruleInWindow(from: String, to: String, hhmm: String): Boolean = core.ruleInWindow(from, to, hhmm)

    fun ruleActionKey(record: TaskRecord): String? = core.ruleActionKey(record)

    fun findRule(records: List<TaskRecord>, query: String): RuleMatchResult = core.findRule(records, query)

    fun changeRule(existing: TaskRecord, args: Map<String, String>): RuleChangeResult = core.changeRule(existing, args)

    fun ruleLabel(record: TaskRecord): String = core.ruleLabel(record)

    fun formatRuleLine(record: TaskRecord, nextRun: String): String = core.formatRuleLine(record, nextRun)

    fun deleteRuleDesc(record: TaskRecord): String = core.deleteRuleDesc(record)

    fun tapRisk(label: String): TapRisk = core.tapRisk(label)

    fun parseToolCall(text: String): ToolCall? = core.parseToolCall(text)?.toKt()

    fun hasDuplicateJsonKeys(raw: String): Boolean = core.hasDuplicateJsonKeys(raw)

    fun formatToolCall(call: ToolCall): String = core.formatToolCall(call.toFfi())

    fun parseCallTurn(text: String): ToolCall? = core.parseCallTurn(text)?.toKt()

    fun toOpenApiJson(spec: ToolSpec): String = core.toOpenApiJson(spec.toFfi())

    fun appSearchNormalize(s: String): String = core.appSearchNormalize(s)

    fun appSearchFilter(query: String, apps: List<AppEntry>): List<AppMatch> {
        val byId = apps.associateBy { it.id }
        val items = apps.map { AppSearchItem(it.id, it.label, it.searchKey, it.isWork) }
        return core.appSearchFilter(query, items).mapNotNull { hit ->
            byId[hit.id]?.let { AppMatch(it, hit.tier) }
        }
    }

    fun noticesSummary(items: List<NoticeView>): String = core.noticesSummary(items.map { it.toFfi() })

    fun noticesSuggestContext(items: List<NoticeView>, targetId: Int): String? =
        core.noticesSuggestContext(items.map { it.toFfi() }, targetId.toUInt())

    private fun NoticeView.toFfi() = NoticeItem(id.toUInt(), app, title, text, postedMs, canReply)

    fun factWorthAsking(message: String): Boolean = core.factWorthAsking(message)

    fun factRequest(message: String, keys: List<String>): LlmRequest {
        val r = core.factRequest(message, keys)
        return LlmRequest(
            system = r.system,
            history = r.history.map { LlmTurn(if (it.role == FfiLlmRole.USER) LlmRole.USER else LlmRole.MODEL, it.text, it.tool) },
            user = r.user,
            maxTokens = r.maxTokens,
            stop = r.stop,
            temperature = r.temperature,
            tools = r.tools.map { it.toKt() },
            userTool = r.userTool,
            images = r.images,
            thinkingTokens = r.thinkingTokens,
        )
    }

    fun factParse(reply: String, message: String): Map<String, String> = core.factParse(reply, message)

    fun factWords(text: String): List<String> = core.factWords(text)

    fun factStems(text: String): Set<String> = core.factStems(text).toSet()

    fun promptsSystem(
        nowIso: String,
        tools: List<ToolSpec>,
        skills: List<Skill>,
        active: List<Skill>,
        facts: String,
        summary: String,
    ): String = core.promptsSystem(
        nowIso,
        tools.map { it.toFfi() },
        skills.map { it.toFfi() },
        active.map { it.toFfi() },
        facts,
        summary,
    )

    fun promptsSummary(): String = core.promptsSummary()

    fun promptsAttachmentDefaultAsk(): String = core.promptsAttachmentDefaultAsk()

    fun promptsAttachmentSystem(): String = core.promptsAttachmentSystem()

    fun promptsAttachmentPictureSummary(): String = core.promptsAttachmentPictureSummary()

    fun promptsAttachmentDocumentSummary(): String = core.promptsAttachmentDocumentSummary()

    fun promptsAttachmentPart(): String = core.promptsAttachmentPart()

    fun promptsAttachmentTranscribe(): String = core.promptsAttachmentTranscribe()

    fun promptsScreenTaskSystem(): String = core.promptsScreenTaskSystem()

    fun promptsScreenTaskUser(
        app: String,
        task: String,
        alreadyDone: String,
        note: String,
        outline: String,
        more: String,
    ): String = core.promptsScreenTaskUser(app, task, alreadyDone, note, outline, more)

    fun promptsRuleReply(note: String, messages: List<String>): String = core.promptsRuleReply(note, messages)

    fun promptsTaskInputPlain(request: String): String = core.promptsTaskInputPlain(request)

    fun promptsTaskInputWithReads(request: String, reads: String): String =
        core.promptsTaskInputWithReads(request, reads)

    private val toolSpecsByName: Map<String, ToolSpec> by lazy {
        core.allToolSpecs().associate { it.name to it.toKt() }
    }

    fun allToolSpecs(): List<ToolSpec> = core.allToolSpecs().map { it.toKt() }

    fun spec(name: String): ToolSpec =
        toolSpecsByName[name] ?: error("Unknown tool spec '$name' in Rust core")

    fun toolRegistryValidate(specs: List<ToolSpec>, call: ToolCall): String? =
        core.toolRegistryValidate(specs.map { it.toFfi() }, call.toFfi())

    fun toolRegistryNormalize(specs: List<ToolSpec>, call: ToolCall): ToolCall =
        core.toolRegistryNormalize(specs.map { it.toFfi() }, call.toFfi()).toKt()

    fun parseSkill(id: String, text: String, knownTools: Set<String>): Skill? =
        core.parseSkill(id, text, knownTools.toList())?.toKt()

    fun skillsIndex(skills: List<Skill>): String =
        core.skillsIndex(skills.map { it.toFfi() })

    fun searchTools(
        query: String,
        specs: List<ToolSpec>,
        skills: List<Skill>,
    ): List<String> =
        core.searchTools(
            query,
            specs.map { it.toFfi() },
            skills.map { it.toFfi() },
        )
}

internal fun FfiToolCall.toKt() = ToolCall(tool, args)
internal fun ToolCall.toFfi() = FfiToolCall(tool, args)

private fun ParamType.toFfi() = when (this) {
    ParamType.STRING -> FfiParamType.STRING
    ParamType.INT -> FfiParamType.INT
    ParamType.TIME_HHMM -> FfiParamType.TIME_HHMM
    ParamType.DATETIME -> FfiParamType.DATETIME
    ParamType.ENUM -> FfiParamType.ENUM
}

private fun FfiParamType.toKt() = when (this) {
    FfiParamType.STRING -> ParamType.STRING
    FfiParamType.INT -> ParamType.INT
    FfiParamType.TIME_HHMM -> ParamType.TIME_HHMM
    FfiParamType.DATETIME -> ParamType.DATETIME
    FfiParamType.ENUM -> ParamType.ENUM
}

private fun ParamSpec.toFfi() = FfiParamSpec(name, type.toFfi(), description, required, enumValues)
private fun FfiParamSpec.toKt() = ParamSpec(name, paramType.toKt(), description, required, enumValues)

internal fun ToolSpec.toFfi() = FfiToolSpec(name, description, params.map { it.toFfi() }, directReply, directText)
internal fun FfiToolSpec.toKt() = ToolSpec(name, description, params.map { it.toKt() }, directReply, directText)

internal fun Skill.toFfi() = FfiSkill(id = id, name = name, description = description, tools = tools, body = body, examples = examples, search = search)
internal fun FfiSkill.toKt() = Skill(id, name, description, tools, body, examples = examples, search = search)
