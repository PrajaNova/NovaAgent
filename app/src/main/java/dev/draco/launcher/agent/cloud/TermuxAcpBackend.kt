package dev.draco.launcher.agent.cloud

import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelBackend
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.ParamSpec
import dev.draco.launcher.agent.ParamType
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolRegistry
import dev.draco.launcher.agent.nano.NanoPrompt
import dev.draco.launcher.settings.DEFAULT_TERMUX_AGY_URL
import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * Talks to `termux/agy_bridge.py` over localhost HTTP, which drives `agy acp` in Termux.
 * `agy` handles file search/reading, Termux:API, and Shizuku (`rish`) directly, or can emit a
 * launcher `{"calls":[...]}` JSON reply when a launcher-native Android intent/confirm UI fits best.
 */
class TermuxAcpBackend(
    private val http: OkHttpClient,
    private val registry: ToolRegistry,
    baseUrl: String = DEFAULT_TERMUX_AGY_URL,
) : ModelBackend {
    override val source = Source.TERMUX_AGY
    private val cleanUrl = baseUrl.trim().trimEnd('/').ifEmpty { DEFAULT_TERMUX_AGY_URL }

    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        val body = buildJsonObject {
            put("input", input)
            put("now", now.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME))
            putJsonArray("history") {
                for (turn in history) {
                    add(
                        buildJsonObject {
                            put("fromUser", turn.fromUser)
                            put("text", turn.text)
                        },
                    )
                }
            }
            put("toolsPrompt", buildToolsPrompt(now))
        }
        val request = Request.Builder()
            .url("$cleanUrl/prompt")
            .post(body.toString().toRequestBody(JSON_MEDIA))
            .build()
        return parsePromptReply(await(http.newCall(request)))
    }

    suspend fun healthCheck(): Result<String> = runCatching {
        val request = Request.Builder().url("$cleanUrl/health").get().build()
        val raw = await(http.newCall(request))
        val obj = parseObject(raw)
        val ok = (obj["ok"] as? JsonPrimitive)?.booleanOrNull == true
        if (!ok) {
            val err = (obj["error"] as? JsonPrimitive)?.content ?: "Bridge not ready"
            throw IOException(err)
        }
        val agent = (obj["agent"] as? JsonObject)?.get("name") as? JsonPrimitive
        agent?.content ?: "Antigravity ACP"
    }

    private fun parsePromptReply(raw: String): ModelReply {
        val obj = parseObject(raw)
        val text = (obj["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
            ?: return ModelReply.Invalid("missing text")
        if (text.isEmpty()) return ModelReply.Invalid("empty reply")
        val trimmed = text.trimStart()
        if (trimmed.startsWith("{") || trimmed.startsWith("```")) {
            val parsed = NanoPrompt.parse(text)
            if (parsed !is ModelReply.Invalid) return parsed
        }
        return ModelReply.Answer(text)
    }

    private fun parseObject(raw: String): JsonObject = try {
        json.parseToJsonElement(raw) as? JsonObject ?: throw IOException("Termux bridge reply is not an object")
    } catch (e: IllegalArgumentException) {
        throw IOException("Termux bridge reply is not JSON", e)
    }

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
                            val respBody = resp.body?.string().orEmpty()
                            if (!resp.isSuccessful) {
                                val err = runCatching {
                                    (json.parseToJsonElement(respBody) as? JsonObject)?.get("error") as? JsonPrimitive
                                }.getOrNull()?.content
                                throw IOException(err ?: "Termux bridge HTTP ${resp.code}")
                            }
                            respBody.ifBlank { throw IOException("Termux bridge empty body") }
                        }
                    }
                    cont.resumeWith(result)
                }
            },
        )
    }

    private fun buildToolsPrompt(now: LocalDateTime): String = buildString {
        appendLine(AgentSystemPrompt.text(now))
        appendLine("You have full Termux shell/file access via phone-agent skill for searching /sdcard, reading files, Termux:API, and Shizuku (rish).")
        appendLine("Do those directly and answer in short plain text (no markdown).")
        appendLine("Only if a Draco Launcher UI/intent tool is better (calls, SMS confirm, alarms, timers, calendar, notes, reminders, opening apps), reply with ONLY JSON:")
        appendLine("""{"calls":[{"tool":"<name>","args":{"<param>":"<value>"}}]}""")
        appendLine("Launcher tools:")
        registry.specs.forEach { s ->
            appendLine("${s.name}(${s.params.joinToString(", ") { describe(it) }}) - ${s.description}")
        }
    }.trim()

    private fun describe(p: ParamSpec): String {
        val t = when (p.type) {
            ParamType.STRING -> "string"
            ParamType.INT -> "int"
            ParamType.TIME_HHMM -> "HH:mm"
            ParamType.DATETIME -> "yyyy-MM-ddTHH:mm"
            ParamType.ENUM -> p.enumValues.joinToString("|")
        }
        return "${p.name}:$t${if (p.required) "" else "?"}"
    }

    private companion object {
        val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        val json = Json { ignoreUnknownKeys = true }
    }
}
