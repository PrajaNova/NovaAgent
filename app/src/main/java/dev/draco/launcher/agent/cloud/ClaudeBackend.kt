package dev.draco.launcher.agent.cloud

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.models.messages.MessageCreateParams
import com.anthropic.models.messages.OutputConfig
import com.anthropic.models.messages.StopReason
import com.anthropic.models.messages.Tool
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelBackend
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/** Claude Messages API via the official Anthropic Java SDK. */
class ClaudeBackend(
    clientFactory: () -> AnthropicClient,
    private val registry: ToolRegistry,
    private val model: String = "claude-opus-5-5",
) : ModelBackend {
    constructor(client: AnthropicClient, registry: ToolRegistry, model: String = "claude-opus-5-5") :
        this({ client }, registry, model)

    override val source = Source.CLOUD_CLAUDE

    /** The SDK client (OkHttp + Jackson) is built on the first request, off the main thread. */
    private val client by lazy(clientFactory)
    private val tools: List<Tool> by lazy { registry.specs.map(::toTool) }

    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        val message = runInterruptible(Dispatchers.IO) {
            val params = MessageCreateParams.builder()
                .model(model)
                .maxTokens(4096L)
                .system(AgentSystemPrompt.text(now))
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                .apply {
                    tools.forEach { addTool(it) }
                    for (turn in CloudTools.mergeTurns(history, input)) {
                        if (turn.fromUser) addUserMessage(turn.text) else addAssistantMessage(turn.text)
                    }
                }
                .putAdditionalHeader("anthropic-beta", "server-side-fallback-2026-07-01")
                .putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
                .build()
            client.messages().create(params)
        }

        if (message.stopReason().orElse(null) == StopReason.REFUSAL) return ModelReply.Invalid("refused")

        val toolUses = message.content().mapNotNull { it.toolUse().orElse(null) }
        if (toolUses.isNotEmpty()) {
            return ModelReply.Calls(
                toolUses.map { use ->
                    val input = use._input().asObject().orElse(null)
                        ?: return ModelReply.Invalid("tool input is not an object")
                    val args = LinkedHashMap<String, String>()
                    for ((k, v) in input) {
                        if (v.isNull() || v.isMissing()) continue
                        args[k] = scalar(v) ?: return ModelReply.Invalid("nested arg")
                    }
                    ToolCall(use.name(), args)
                },
            )
        }

        val text = message.content().mapNotNull { it.text().orElse(null)?.text() }.joinToString("").trim()
        return if (text.isEmpty()) ModelReply.Invalid("empty reply") else ModelReply.Answer(text)
    }

    private fun scalar(v: JsonValue): String? {
        v.asString().orElse(null)?.let { return it }
        v.asBoolean().orElse(null)?.let { return it.toString() }
        v.asNumber().orElse(null)?.let { return CloudTools.plainNumber(it.toString()) }
        return null
    }

    private fun toTool(spec: dev.draco.launcher.agent.ToolSpec): Tool {
        val props = Tool.InputSchema.Properties.builder()
        spec.params.forEach { p -> props.putAdditionalProperty(p.name, JsonValue.from(CloudTools.property(p))) }
        val schema = Tool.InputSchema.builder().properties(props.build())
        val required = spec.params.filter { it.required }.map { it.name }
        if (required.isNotEmpty()) schema.required(required)
        return Tool.builder().name(spec.name).description(spec.description).inputSchema(schema.build()).build()
    }

    companion object {
        /**
         * The production SDK client: no SDK retries (the router owns the 15 s budget and the fallback) and a
         * per-request timeout of [timeout]. [baseUrl] is only for tests.
         */
        fun client(apiKey: String, timeout: Duration = Duration.ofSeconds(15), baseUrl: String? = null): AnthropicClient =
            AnthropicOkHttpClient.builder()
                .apiKey(apiKey)
                .maxRetries(0)
                .timeout(timeout)
                .apply { if (baseUrl != null) baseUrl(baseUrl) }
                .build()
    }
}
