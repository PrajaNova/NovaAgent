package dev.draco.launcher.agent.nano

import com.google.mlkit.genai.common.DownloadStatus
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.prompt.Generation
import com.google.mlkit.genai.prompt.GenerativeModel
import dev.draco.launcher.agent.ChatTurn
import dev.draco.launcher.agent.ModelReply
import dev.draco.launcher.agent.NanoModel
import dev.draco.launcher.agent.NanoStatus
import dev.draco.launcher.agent.Source
import dev.draco.launcher.agent.ToolRegistry
import java.time.LocalDateTime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** Gemini Nano via the ML Kit GenAI Prompt API. All ML Kit types stay in this file. */
class NanoBackend(private val registry: ToolRegistry) : NanoModel {
    override val source = Source.NANO

    // Created on first use; creation itself must never crash the app on devices without AICore.
    private val client: GenerativeModel? by lazy {
        try {
            Generation.getClient()
        } catch (e: Exception) {
            null
        }
    }

    override suspend fun status(): NanoStatus {
        val c = client ?: return NanoStatus.UNAVAILABLE
        return try {
            when (c.checkStatus()) {
                FeatureStatus.AVAILABLE -> NanoStatus.AVAILABLE
                FeatureStatus.DOWNLOADABLE -> NanoStatus.DOWNLOADABLE
                FeatureStatus.DOWNLOADING -> NanoStatus.DOWNLOADING
                else -> NanoStatus.UNAVAILABLE
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            NanoStatus.UNAVAILABLE
        }
    }

    override fun download(): Flow<NanoStatus> {
        val c = client ?: return flow { emit(NanoStatus.UNAVAILABLE) }
        return c.download()
            .map { s ->
                when (s) {
                    is DownloadStatus.DownloadCompleted -> NanoStatus.AVAILABLE
                    is DownloadStatus.DownloadFailed -> NanoStatus.UNAVAILABLE
                    else -> NanoStatus.DOWNLOADING
                }
            }
            .catch { e ->
                if (e is CancellationException) throw e
                emit(NanoStatus.UNAVAILABLE)
            }
    }

    override suspend fun complete(input: String, now: LocalDateTime, history: List<ChatTurn>): ModelReply {
        val c = client ?: return ModelReply.Invalid("Nano unavailable")
        val text = try {
            c.generateContent(NanoPrompt.build(registry, input, now, history)).candidates.firstOrNull()?.text
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return ModelReply.Invalid(e.message ?: "Nano error")
        } ?: return ModelReply.Invalid("empty response")
        return NanoPrompt.parse(text)
    }
}
