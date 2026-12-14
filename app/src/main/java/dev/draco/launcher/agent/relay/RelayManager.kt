package dev.draco.launcher.agent.relay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import dev.draco.launcher.agent.acp.AcpTransport
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import javax.net.SocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

enum class RelayHealth {
    READY,
    STARTING,
    NOT_INSTALLED,
    EXTERNAL_APPS_OFF,
    NO_PERMISSION,
    BAD_TOKEN,
    DOWN,
}

sealed interface StartResult {
    data object Started : StartResult
    data object NotInstalled : StartResult
    data object ExternalAppsOff : StartResult
    data object NoPermission : StartResult
    data class Failed(val reason: String) : StartResult
}

interface RelayStarter {
    fun start(token: String, port: Int): StartResult
}

/**
 * Starts `draco-relay` in Termux via `com.termux.RUN_COMMAND` targeting `RunCommandService`.
 */
class TermuxRelayStarter(context: Context) : RelayStarter {
    private val appContext = context.applicationContext

    override fun start(token: String, port: Int): StartResult {
        if (!isTermuxInstalled()) {
            Log.i(TAG, "Termux package $TERMUX_PACKAGE not installed")
            return StartResult.NotInstalled
        }
        if (ContextCompat.checkSelfPermission(appContext, PERMISSION_RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "Missing permission $PERMISSION_RUN_COMMAND")
            return StartResult.NoPermission
        }
        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, SERVICE_RUN_COMMAND)
            putExtra(EXTRA_COMMAND_PATH, RELAY_BIN_PATH)
            putExtra(EXTRA_ARGUMENTS, arrayOf("--token", token, "--port", port.toString()))
            putExtra(EXTRA_BACKGROUND, true)
        }
        return try {
            val started = appContext.startForegroundService(intent)
            if (started == null) {
                Log.w(TAG, "Termux RunCommandService not found")
                StartResult.NotInstalled
            } else {
                Log.i(TAG, "Sent RUN_COMMAND to start relay on port $port")
                StartResult.Started
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "SecurityException starting Termux RunCommandService: ${e.message}")
            StartResult.NoPermission
        } catch (e: IllegalStateException) {
            Log.w(TAG, "Unable to start Termux RunCommandService: ${e.message}")
            StartResult.Failed(e.message ?: "Unable to start Termux service")
        }
    }

    private fun isTermuxInstalled(): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.packageManager.getPackageInfo(TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        private const val TAG = "DracoRelay"
        const val TERMUX_PACKAGE = "com.termux"
        const val SERVICE_RUN_COMMAND = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val RELAY_BIN_PATH = "/data/data/com.termux/files/home/.local/bin/draco-relay"
    }
}

/**
 * Line-delimited [AcpTransport] backed by an authenticated loopback [Socket].
 */
class SocketRelayTransport(
    private val socket: Socket,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : AcpTransport {
    private val closed = AtomicBoolean(false)
    private val writeLock = Any()
    private val output = socket.getOutputStream()
    private val readerScope = CoroutineScope(SupervisorJob() + io)

    override suspend fun send(line: String) {
        if (closed.get()) throw IOException("relay transport closed")
        val payload = (if (line.endsWith('\n')) line else "$line\n").toByteArray(Charsets.UTF_8)
        withContext(io) {
            synchronized(writeLock) {
                if (closed.get()) throw IOException("relay transport closed")
                output.write(payload)
                output.flush()
            }
        }
    }

    override val incoming: Flow<String> = flow {
        val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        try {
            while (currentCoroutineContext().isActive && !closed.get()) {
                val line = readNextLine(reader) ?: break
                emit(line)
            }
        } finally {
            close()
        }
    }

    private suspend fun readNextLine(reader: BufferedReader): String? =
        suspendCancellableCoroutine { cont ->
            val cancelled = AtomicBoolean(false)
            val task = readerScope.launch {
                try {
                    val line = try {
                        reader.readLine()
                    } catch (e: IOException) {
                        if (closed.get()) null else throw e
                    }
                    if (!cancelled.get() && cont.isActive) {
                        cont.resume(line)
                    }
                } catch (t: Throwable) {
                    if (!cancelled.get() && cont.isActive) {
                        cont.resumeWithException(t)
                    }
                }
            }
            cont.invokeOnCancellation {
                cancelled.set(true)
                close()
                task.cancel()
            }
        }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            readerScope.cancel()
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }
    }
}

/**
 * Manages the Termux ACP relay lifecycle: token handshake, Termux launch, health probing, and warm-up.
 */
class RelayManager(
    private val tokens: () -> String,
    private val starter: RelayStarter,
    private val sockets: SocketFactory,
    private val port: Int = DEFAULT_PORT,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _health = MutableStateFlow(RelayHealth.DOWN)
    val health: StateFlow<RelayHealth> = _health.asStateFlow()

    private val connectMutex = Mutex()
    private val warmUpScope = CoroutineScope(SupervisorJob() + io)
    private val warmUpJob = AtomicReference<Job?>(null)

    private sealed interface HandshakeResult {
        data class Ok(val socket: Socket) : HandshakeResult
        data class Refused(val error: String) : HandshakeResult
        data class IoError(val cause: IOException) : HandshakeResult
    }

    suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport> {
        warmUpJob.getAndSet(null)?.cancel()
        return connectMutex.withLock {
            val token = try {
                withContext(io) { tokens() }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _health.value = RelayHealth.DOWN
                return@withLock Result.failure(t)
            }

            val boundMs = timeoutMs.coerceAtLeast(1L)
            when (val initial = tryHandshake(agent, token, minOf(boundMs, HANDSHAKE_TIMEOUT_MS))) {
                is HandshakeResult.Ok -> {
                    initial.socket.soTimeout = 0
                    _health.value = RelayHealth.READY
                    return@withLock Result.success(SocketRelayTransport(initial.socket, io))
                }
                is HandshakeResult.Refused -> {
                    if (initial.error != ERROR_BAD_TOKEN) {
                        _health.value = RelayHealth.DOWN
                        return@withLock Result.failure(IOException("Relay refused connection: ${initial.error}"))
                    }
                }
                is HandshakeResult.IoError -> Unit
            }

            _health.value = RelayHealth.STARTING
            val startResult = try {
                withContext(io) { starter.start(token, port) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _health.value = RelayHealth.DOWN
                return@withLock Result.failure(t)
            }
            mapStartFailure(startResult)?.let { failedHealth ->
                _health.value = failedHealth
                return@withLock Result.failure(IOException("Relay start failed: $failedHealth"))
            }

            val connected = withTimeoutOrNull(boundMs) {
                while (currentCoroutineContext().isActive) {
                    when (val attempt = tryHandshake(agent, token, minOf(boundMs, HANDSHAKE_TIMEOUT_MS))) {
                        is HandshakeResult.Ok -> {
                            attempt.socket.soTimeout = 0
                            _health.value = RelayHealth.READY
                            return@withTimeoutOrNull Result.success<AcpTransport>(
                                SocketRelayTransport(attempt.socket, io),
                            )
                        }
                        is HandshakeResult.Refused -> {
                            val next = if (attempt.error == ERROR_BAD_TOKEN) RelayHealth.BAD_TOKEN else RelayHealth.DOWN
                            _health.value = next
                            return@withTimeoutOrNull Result.failure<AcpTransport>(
                                IOException("Relay refused after start: ${attempt.error}"),
                            )
                        }
                        is HandshakeResult.IoError -> delay(RETRY_DELAY_MS)
                    }
                }
                Result.failure(IOException("Relay connection cancelled"))
            }
            connected ?: run {
                _health.value = RelayHealth.DOWN
                Result.failure(IOException("Timed out connecting to relay after ${timeoutMs}ms"))
            }
        }
    }

    suspend fun probe(agent: String, timeoutMs: Long = DEFAULT_PROBE_TIMEOUT_MS): RelayHealth {
        warmUpJob.getAndSet(null)?.cancel()
        val token = try {
            withContext(io) { tokens() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            _health.value = RelayHealth.DOWN
            return RelayHealth.DOWN
        }
        val next = probeOnce(agent, token, timeoutMs.coerceAtLeast(1L))
        _health.value = next
        return next
    }

    fun warmUp(agent: String) {
        val job = warmUpScope.launch(start = CoroutineStart.LAZY) {
            try {
                val token = tokens()
                if (probeOnce(agent, token, DEFAULT_PROBE_TIMEOUT_MS) == RelayHealth.READY) {
                    _health.value = RelayHealth.READY
                    LOG.info("warmUp($agent) -> READY (already running)")
                    return@launch
                }
                val startResult = starter.start(token, port)
                val failed = mapStartFailure(startResult)
                if (failed != null) {
                    _health.value = failed
                    LOG.info("warmUp($agent) -> $failed")
                    return@launch
                }
                _health.value = RelayHealth.STARTING
                val finalHealth = withTimeoutOrNull(WARMUP_TIMEOUT_MS) {
                    while (isActive) {
                        val h = probeOnce(agent, token, DEFAULT_PROBE_TIMEOUT_MS)
                        if (h == RelayHealth.READY || h == RelayHealth.BAD_TOKEN) {
                            return@withTimeoutOrNull h
                        }
                        delay(RETRY_DELAY_MS)
                    }
                    RelayHealth.DOWN
                } ?: RelayHealth.DOWN
                _health.value = finalHealth
                LOG.info("warmUp($agent) -> $finalHealth")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                LOG.warning("warmUp($agent) failed: ${t.message}")
                _health.value = RelayHealth.DOWN
            }
        }
        warmUpJob.getAndSet(job)?.cancel()
        job.start()
    }

    private suspend fun probeOnce(agent: String, token: String, timeoutMs: Long): RelayHealth {
        val result = withTimeoutOrNull(timeoutMs) {
            tryHandshake(agent, token, timeoutMs)
        }
        return when (result) {
            is HandshakeResult.Ok -> {
                closeQuietly(result.socket)
                RelayHealth.READY
            }
            is HandshakeResult.Refused -> {
                if (result.error == ERROR_BAD_TOKEN) RelayHealth.BAD_TOKEN else RelayHealth.DOWN
            }
            is HandshakeResult.IoError, null -> RelayHealth.DOWN
        }
    }

    private suspend fun tryHandshake(agent: String, token: String, readTimeoutMs: Long): HandshakeResult =
        suspendCancellableCoroutine { cont ->
            val socketRef = AtomicReference<Socket?>(null)
            val cancelled = AtomicBoolean(false)
            val task = warmUpScope.launch {
                val result = try {
                    val socket = sockets.createSocket(LOOPBACK_HOST, port)
                    if (!socketRef.compareAndSet(null, socket) || cancelled.get()) {
                        closeQuietly(socket)
                        return@launch
                    }
                    socket.soTimeout = readTimeoutMs.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
                    val hello = buildJsonObject {
                        put("token", token)
                        put("agent", agent)
                    }.toString() + "\n"
                    val out = socket.getOutputStream()
                    out.write(hello.toByteArray(Charsets.UTF_8))
                    out.flush()

                    val line = readHandshakeLine(socket.getInputStream())
                    if (line == null) {
                        closeQuietly(socket)
                        HandshakeResult.IoError(IOException("Relay closed during handshake"))
                    } else {
                        val obj = try {
                            json.parseToJsonElement(line) as? JsonObject
                        } catch (_: IllegalArgumentException) {
                            null
                        }
                        if (obj == null) {
                            closeQuietly(socket)
                            HandshakeResult.IoError(IOException("Invalid handshake JSON"))
                        } else if ((obj["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
                            HandshakeResult.Ok(socket)
                        } else {
                            val err = (obj["error"] as? JsonPrimitive)?.contentOrNull ?: "refused"
                            closeQuietly(socket)
                            HandshakeResult.Refused(err)
                        }
                    }
                } catch (e: IOException) {
                    closeQuietly(socketRef.get())
                    HandshakeResult.IoError(e)
                }
                if (!cancelled.get() && cont.isActive) {
                    cont.resume(result)
                } else if (result is HandshakeResult.Ok) {
                    closeQuietly(result.socket)
                }
            }
            cont.invokeOnCancellation {
                cancelled.set(true)
                closeQuietly(socketRef.get())
                task.cancel()
            }
        }

    private fun closeQuietly(socket: Socket?) {
        if (socket == null) return
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun readHandshakeLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (buf.size() < MAX_HANDSHAKE_BYTES) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) {
                return String(buf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
            }
            buf.write(b)
        }
        throw IOException("Handshake line exceeded $MAX_HANDSHAKE_BYTES bytes")
    }

    private fun mapStartFailure(result: StartResult): RelayHealth? = when (result) {
        StartResult.Started -> null
        StartResult.NotInstalled -> RelayHealth.NOT_INSTALLED
        StartResult.NoPermission -> RelayHealth.NO_PERMISSION
        StartResult.ExternalAppsOff -> RelayHealth.EXTERNAL_APPS_OFF
        is StartResult.Failed -> RelayHealth.DOWN
    }

    companion object {
        const val DEFAULT_PORT = 8766
        const val DEFAULT_PROBE_TIMEOUT_MS = 300L
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val ERROR_BAD_TOKEN = "bad token"
        private const val MAX_HANDSHAKE_BYTES = 4096
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        private const val RETRY_DELAY_MS = 100L
        private const val WARMUP_TIMEOUT_MS = 5_000L
        private val json = Json { ignoreUnknownKeys = true }
        private val LOG: Logger = Logger.getLogger("DracoRelay")
    }
}
