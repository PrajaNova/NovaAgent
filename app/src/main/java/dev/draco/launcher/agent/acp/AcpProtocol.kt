package dev.draco.launcher.agent.acp

import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Multi-modal content block carried in ACP prompts, message chunks, and tool updates. */
sealed interface ContentBlock {
    data class Text(val text: String) : ContentBlock
    data class Image(val mimeType: String, val base64: String) : ContentBlock
    data class ResourceLink(
        val uri: String,
        val name: String,
        val mimeType: String? = null,
        val size: Long? = null,
    ) : ContentBlock

    data class Resource(
        val uri: String,
        val mimeType: String? = null,
        val text: String? = null,
    ) : ContentBlock

    data class Unknown(val type: String) : ContentBlock
}

/** Permission option offered by an ACP agent in `session/request_permission`. */
data class PermissionOption(
    val optionId: String,
    val name: String,
    val kind: String,
)

/** Agent metadata returned by `initialize`. */
data class AgentInfo(
    val name: String,
    val version: String = "",
    val title: String? = null,
)

data class HttpHeader(val name: String, val value: String)

data class EnvVar(val name: String, val value: String)

/** MCP server configuration passed to `session/new`. */
sealed interface McpServer {
    val name: String

    data class Http(
        override val name: String,
        val url: String,
        val headers: List<HttpHeader> = emptyList(),
    ) : McpServer

    data class Sse(
        override val name: String,
        val url: String,
        val headers: List<HttpHeader> = emptyList(),
    ) : McpServer

    data class Stdio(
        override val name: String,
        val command: String,
        val args: List<String> = emptyList(),
        val env: List<EnvVar> = emptyList(),
    ) : McpServer
}

/** Streamed events emitted during an ACP `session/prompt` turn. */
sealed interface AcpEvent {
    data class MessageChunk(val block: ContentBlock) : AcpEvent
    data class ThoughtChunk(val text: String) : AcpEvent
    data class ToolCall(
        val id: String,
        val title: String,
        val kind: String,
        val status: String,
        val rawInput: JsonElement? = null,
        /** agy's non-spec tool id (e.g. `call_mcp_tool`, `read_file`); its [title] is display text. */
        val name: String? = null,
        /** agy's non-spec `args` copy of the input, kept so the policy can check it matches [rawInput]. */
        val args: JsonElement? = null,
    ) : AcpEvent

    data class ToolCallUpdate(
        val id: String,
        val status: String,
        val content: List<ContentBlock>,
    ) : AcpEvent

    data class Plan(val entries: List<String>) : AcpEvent
    data class PermissionRequest(
        val requestId: JsonElement,
        val toolCall: ToolCall,
        val options: List<PermissionOption>,
        /** The raw request JSON repeated a key somewhere, so the parsed values may not be what runs. */
        val duplicateKeys: Boolean = false,
    ) : AcpEvent

    data class Finished(val stopReason: String) : AcpEvent
    data class Error(val message: String) : AcpEvent
}

/** JSON-RPC error returned by the ACP agent. */
class AcpException(val code: Int, message: String) : IOException(message)

internal object AcpProtocol {
    val json = Json { ignoreUnknownKeys = true }

    fun jsonRpcRequest(id: Long, method: String, params: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            put("params", params)
        }.toString()

    fun jsonRpcNotification(method: String, params: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("method", method)
            put("params", params)
        }.toString()

    fun jsonRpcResult(id: JsonElement, result: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("result", result)
        }.toString()

    fun jsonRpcError(id: JsonElement, code: Int, message: String): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            putJsonObject("error") {
                put("code", code)
                put("message", message)
            }
        }.toString()

    fun ContentBlock.toJson(): JsonObject = when (this) {
        is ContentBlock.Text -> buildJsonObject {
            put("type", "text")
            put("text", text)
        }

        is ContentBlock.Image -> buildJsonObject {
            put("type", "image")
            put("mimeType", mimeType)
            put("data", base64)
        }

        is ContentBlock.ResourceLink -> buildJsonObject {
            put("type", "resource_link")
            put("uri", uri)
            put("name", name)
            mimeType?.let { put("mimeType", it) }
            size?.let { put("size", it) }
        }

        is ContentBlock.Resource -> buildJsonObject {
            put("type", "resource")
            putJsonObject("resource") {
                put("uri", uri)
                mimeType?.let { put("mimeType", it) }
                text?.let { put("text", it) }
            }
        }

        is ContentBlock.Unknown -> buildJsonObject {
            put("type", type)
        }
    }

    fun McpServer.toJson(): JsonObject = when (this) {
        is McpServer.Http -> encodeRemoteServer("http", name, url, headers)
        is McpServer.Sse -> encodeRemoteServer("sse", name, url, headers)
        is McpServer.Stdio -> buildJsonObject {
            put("name", name)
            put("command", command)
            putJsonArray("args") { args.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("env") {
                env.forEach { entry ->
                    add(
                        buildJsonObject {
                            put("name", entry.name)
                            put("value", entry.value)
                        },
                    )
                }
            }
        }
    }

    private fun encodeRemoteServer(
        type: String,
        name: String,
        url: String,
        headers: List<HttpHeader>,
    ): JsonObject = buildJsonObject {
        put("type", type)
        put("name", name)
        put("url", url)
        putJsonArray("headers") {
            headers.forEach { header ->
                add(
                    buildJsonObject {
                        put("name", header.name)
                        put("value", header.value)
                    },
                )
            }
        }
    }

    fun parseAgentInfo(result: JsonObject): AgentInfo {
        val info = result["agentInfo"] as? JsonObject ?: return AgentInfo(name = "ACP Agent")
        return AgentInfo(
            name = info.str("name") ?: info.str("title") ?: "ACP Agent",
            version = info.str("version") ?: "",
            title = info.str("title"),
        )
    }

    fun parseContentBlock(obj: JsonObject): ContentBlock {
        val type = obj.str("type") ?: return ContentBlock.Unknown("")
        return when (type) {
            "text" -> ContentBlock.Text(obj.str("text") ?: "")
            "image" -> ContentBlock.Image(
                mimeType = obj.str("mimeType") ?: "image/png",
                base64 = obj.str("data") ?: obj.str("base64") ?: "",
            )

            "resource_link" -> ContentBlock.ResourceLink(
                uri = obj.str("uri") ?: "",
                name = obj.str("name") ?: "",
                mimeType = obj.str("mimeType"),
                size = (obj["size"] as? JsonPrimitive)?.longOrNull,
            )

            "resource" -> {
                val res = (obj["resource"] as? JsonObject) ?: obj
                ContentBlock.Resource(
                    uri = res.str("uri") ?: "",
                    mimeType = res.str("mimeType"),
                    text = res.str("text"),
                )
            }

            else -> ContentBlock.Unknown(type)
        }
    }

    /** Handles both ACP spec (`toolCallId`/`title`/`kind`/`rawInput`) and agy (`name`/`args`) shapes. */
    fun parseToolCall(obj: JsonObject): AcpEvent.ToolCall = AcpEvent.ToolCall(
        id = obj.scalar("toolCallId") ?: obj.scalar("id") ?: "",
        title = obj.str("title") ?: obj.str("name") ?: "tool",
        kind = obj.str("kind") ?: "other",
        status = obj.str("status") ?: "pending",
        rawInput = obj["rawInput"]?.takeUnless { it is JsonNull }
            ?: obj["args"]?.takeUnless { it is JsonNull },
        name = obj.str("name")?.trim()?.takeIf { it.isNotEmpty() },
        args = obj["args"]?.takeUnless { it is JsonNull },
    )

    fun parseSessionUpdate(update: JsonObject): AcpEvent? = when (update.str("sessionUpdate")) {
        "agent_message_chunk" -> (update["content"] as? JsonObject)?.let {
            AcpEvent.MessageChunk(parseContentBlock(it))
        }

        "agent_thought_chunk" -> (update["content"] as? JsonObject)?.str("text")?.let {
            AcpEvent.ThoughtChunk(it)
        }

        "tool_call" -> parseToolCall((update["toolCall"] as? JsonObject) ?: update)
        "tool_call_update" -> {
            val id = update.scalar("toolCallId") ?: update.scalar("id") ?: ""
            val status = update.str("status") ?: ""
            val content = parseToolCallContent(update["content"] as? JsonArray)
            AcpEvent.ToolCallUpdate(id = id, status = status, content = content)
        }

        "plan" -> {
            val entries = (update["entries"] as? JsonArray)?.mapNotNull { elem ->
                when (elem) {
                    is JsonObject -> elem.str("content")
                    is JsonPrimitive -> elem.takeIf { it.isString }?.content
                    else -> null
                }
            }.orEmpty()
            AcpEvent.Plan(entries)
        }

        else -> null
    }

    private fun parseToolCallContent(array: JsonArray?): List<ContentBlock> =
        array?.mapNotNull { elem ->
            val item = elem as? JsonObject ?: return@mapNotNull null
            if (item.str("type") == "content") {
                (item["content"] as? JsonObject)?.let(::parseContentBlock)
            } else {
                parseContentBlock(item)
            }
        }.orEmpty()

    fun parsePermissionRequest(
        requestId: JsonElement,
        params: JsonObject,
        duplicateKeys: Boolean = false,
    ): AcpEvent.PermissionRequest {
        val toolObj = (params["toolCall"] as? JsonObject) ?: JsonObject(emptyMap())
        val options = (params["options"] as? JsonArray)?.mapNotNull { elem ->
            val opt = elem as? JsonObject ?: return@mapNotNull null
            val optionId = opt.scalar("optionId") ?: return@mapNotNull null
            PermissionOption(
                optionId = optionId,
                name = opt.str("name") ?: optionId,
                kind = opt.str("kind") ?: "allow_once",
            )
        }.orEmpty()
        return AcpEvent.PermissionRequest(
            requestId = requestId,
            toolCall = parseToolCall(toolObj),
            options = options,
            duplicateKeys = duplicateKeys,
        )
    }
}

internal fun JsonObject.str(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

internal fun JsonObject.scalar(key: String): String? =
    (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

internal fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
