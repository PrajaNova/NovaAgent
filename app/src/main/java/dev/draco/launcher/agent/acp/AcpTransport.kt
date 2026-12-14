package dev.draco.launcher.agent.acp

import kotlinx.coroutines.flow.Flow

/** Line-delimited JSON-RPC transport for an ACP agent connection. */
interface AcpTransport {
    suspend fun send(line: String)
    val incoming: Flow<String>
    fun close()
}
