package dev.draco.launcher.agent

import java.time.LocalDateTime
import kotlinx.coroutines.flow.Flow

enum class NanoStatus { AVAILABLE, DOWNLOADABLE, DOWNLOADING, UNAVAILABLE }

interface ModelBackend {
    val source: Source

    /** May throw; the router catches everything except cancellation. */
    suspend fun complete(input: String, now: LocalDateTime): ModelReply
}

interface NanoModel : ModelBackend {
    suspend fun status(): NanoStatus
    fun download(): Flow<NanoStatus>
}
