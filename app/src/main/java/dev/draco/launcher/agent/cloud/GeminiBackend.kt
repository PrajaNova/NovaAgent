package dev.draco.launcher.agent.cloud

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelBackend
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolCall
import dev.draco.launcher.agent.ToolRegistry
import java.io.IOException
import java.time.LocalDateTime
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.RequestBody.Companion.toRequestBody

/** Gemini REST `generateContent` with function calling. */
class GeminiBackend(
    private val http: OkHttpClient,
    private val apiKey: String,
    private val registry: ToolRegistry,
    private val model: String = "gemini-flash-latest",
    private val baseUrl: String = "https://generativelanguage.googleapis.com",
) : ModelBackend {
    override val source = Source.CLOUD_GEMINI

    private val tools: JsonArray by lazy { buildTools() }

    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        val body = buildJsonObject {
            putJsonObject("systemInstruction") {
                putJsonArray("parts") { add(buildJsonObject { put("text", AgentSystemPrompt.text(now)) }) }
            }
            putJsonArray("contents") {
                for (turn in CloudTools.mergeTurns(history, input)) {
                    add(
                        buildJsonObject {
                            put("role", if (turn.fromUser) "user" else "model")
                            putJsonArray("parts") { add(buildJsonObject { put("text", turn.text) }) }
                        },
                    )
                }
            }
            put("tools", tools)
        }
        val request = Request.Builder()
            .url("$baseUrl/v1beta/models/$model:generateContent")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return parse(await(http.newCall(request)))
    }

    /** Runs [call] on OkHttp's dispatcher; cancelling the coroutine cancels the call (closing its socket). */
    private suspend fun await(call: Call): String = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    cont.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use { resp ->
                            if (!resp.isSuccessful) throw IOException("Gemini HTTP ${resp.code}")
                            resp.body?.string() ?: throw IOException("Gemini empty body")
                        }
                    }
                    cont.resumeWith(result)
                }
            },
        )
    }

    private fun parse(raw: String): ModelReply {
        val root = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (e: IllegalArgumentException) {
            throw IOException("Gemini reply is not JSON", e)
        } ?: throw IOException("Gemini reply is not an object")
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
            ?: throw IOException("Gemini reply has no candidate")
        val parts = ((candidate["content"] as? JsonObject)?.get("parts") as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?: return ModelReply.Invalid("no content")

        val calls = parts.mapNotNull { it["functionCall"] as? JsonObject }
        if (calls.isNotEmpty()) {
            return ModelReply.Calls(
                calls.map { fc ->
                    val name = (fc["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: return ModelReply.Invalid("function call without name")
                    val args = when (val a = fc["args"]) {
                        null, JsonNull -> emptyMap()
                        is JsonObject -> a
                        else -> return ModelReply.Invalid("bad args")
                    }
                    ToolCall(
                        name,
                        args.filterValues { it !is JsonNull }
                            .mapValues { (_, v) -> scalar(v) ?: return ModelReply.Invalid("nested arg") },
                    )
                },
            )
        }
        val text = parts
            .filterNot { (it["thought"] as? JsonPrimitive)?.booleanOrNull == true }
            .mapNotNull { (it["text"] as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            .joinToString("")
            .trim()
        return if (text.isEmpty()) ModelReply.Invalid("empty reply") else ModelReply.Answer(text)
    }

    private fun scalar(v: JsonElement): String? {
        val p = v as? JsonPrimitive ?: return null
        return when {
            p.isString -> p.content
            p.booleanOrNull != null -> p.content
            else -> CloudTools.plainNumber(p.content)
        }
    }

    private fun buildTools(): JsonArray = buildJsonArray {
        add(
            buildJsonObject {
                putJsonArray("functionDeclarations") {
                    registry.specs.forEach { spec ->
                        add(
                            buildJsonObject {
                                put("name", spec.name)
                                put("description", spec.description)
                                // Gemini rejects an OBJECT schema with no properties, so no-arg tools omit it.
                                if (spec.params.isNotEmpty()) {
                                    putJsonObject("parameters") {
                                        put("type", "object")
                                        putJsonObject("properties") {
                                            spec.params.forEach { p -> put(p.name, toJson(CloudTools.property(p))) }
                                        }
                                        val required = spec.params.filter { it.required }.map { it.name }
                                        if (required.isNotEmpty()) {
                                            putJsonArray("required") { required.forEach { add(JsonPrimitive(it)) } }
                                        }
                                    }
                                }
                            },
                        )
                    }
                }
            },
        )
    }

    private fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is String -> JsonPrimitive(value)
        is Map<*, *> -> JsonObject(value.entries.associate { (k, v) -> k.toString() to toJson(v) })
        is List<*> -> JsonArray(value.map(::toJson))
        else -> error("unsupported schema value: $value")
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val json = Json { ignoreUnknownKeys = true }
    }
}
