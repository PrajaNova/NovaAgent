package dev.draco.launcher.agent.relay

import android.app.Activity
import android.app.ForegroundServiceStartNotAllowedException
import android.app.PendingIntent
import android.content.BroadcastReceiver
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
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

/** What "Reset agent connection" did; see [RelayManager.resetConnection]. */
data class RelayResetResult(
    /** False when the old relay couldn't be stopped; the old token is kept. */
    val rotated: Boolean,
    /** An old relay with an unknown token still owns the port; it must be stopped in Termux. */
    val staleRelay: Boolean,
    val health: RelayHealth,
)

/** The parts of [RelayManager] the agent engine needs; a seam for tests. */
interface AgentRelay {
    suspend fun probe(agent: String, timeoutMs: Long = RelayManager.DEFAULT_PROBE_TIMEOUT_MS): RelayHealth

    suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport>

    /** The engine's connection to the relay dropped unexpectedly. */
    fun onConnectionLost() {}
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

    /** Non-blocking one-time read of an asynchronous result delivered after [start]. */
    fun consumeLastResult(): StartResult? = null
}

/**
 * Receives asynchronous `com.termux.RUN_COMMAND` result callbacks sent via Termux's
 * `EXTRA_PENDING_INTENT` and routes them to the active [TermuxRelayStarter] request.
 */
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val requestId = intent.getIntExtra(EXTRA_REQUEST_ID, -1)
        if (requestId != -1) {
            callbacks.remove(requestId)?.invoke(intent)
        }
    }

    companion object {
        const val EXTRA_REQUEST_ID = "dev.draco.launcher.agent.relay.REQUEST_ID"
        internal val callbacks = ConcurrentHashMap<Int, (Intent) -> Unit>()
    }
}

/**
 * Starts `draco-relay` in Termux via `com.termux.RUN_COMMAND` targeting `RunCommandService`.
 *
 * Attaches Termux's `EXTRA_PENDING_INTENT` so Termux can report errors (including
 * `allow-external-apps` policy refusal in the `"result"` bundle's `errmsg`/`stderr`).
 */
class TermuxRelayStarter(context: Context) : RelayStarter {
    private val appContext = context.applicationContext
    private val nextRequestId = AtomicInteger(0)
    private val activeRequestId = AtomicInteger(0)
    private val lastResult = AtomicReference<StartResult?>(null)

    override fun start(token: String, port: Int): StartResult {
        if (!isTermuxInstalled()) {
            Log.i(TAG, "Termux package $TERMUX_PACKAGE not installed")
            return StartResult.NotInstalled
        }
        if (ContextCompat.checkSelfPermission(appContext, PERMISSION_RUN_COMMAND) != PackageManager.PERMISSION_GRANTED) {
            Log.i(TAG, "Missing permission $PERMISSION_RUN_COMMAND")
            return StartResult.NoPermission
        }
        val requestId = nextRequestId.incrementAndGet()
        lastResult.set(null)
        activeRequestId.getAndSet(requestId).takeIf { it != 0 }?.let {
            TermuxResultReceiver.callbacks.remove(it)
        }
        TermuxResultReceiver.callbacks[requestId] = { resultIntent ->
            parseResultIntent(resultIntent)?.let { parsed ->
                if (activeRequestId.get() == requestId) {
                    lastResult.set(parsed)
                }
            }
        }
        val resultIntent = Intent(appContext, TermuxResultReceiver::class.java)
            .putExtra(TermuxResultReceiver.EXTRA_REQUEST_ID, requestId)
        val pendingFlags = PendingIntent.FLAG_ONE_SHOT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pendingIntent = PendingIntent.getBroadcast(appContext, requestId, resultIntent, pendingFlags)

        val intent = Intent(ACTION_RUN_COMMAND).apply {
            setClassName(TERMUX_PACKAGE, SERVICE_RUN_COMMAND)
            putExtra(EXTRA_COMMAND_PATH, RELAY_BIN_PATH)
            putExtra(EXTRA_ARGUMENTS, arrayOf("--token", token, "--port", port.toString()))
            putExtra(EXTRA_BACKGROUND, true)
            putExtra(EXTRA_PENDING_INTENT, pendingIntent)
        }
        return try {
            ContextCompat.startForegroundService(appContext, intent)
            Log.i(TAG, "Sent RUN_COMMAND to start relay on port $port")
            StartResult.Started
        } catch (e: SecurityException) {
            TermuxResultReceiver.callbacks.remove(requestId)
            Log.w(TAG, "SecurityException starting Termux RunCommandService: ${e.message}")
            StartResult.NoPermission
        } catch (e: ForegroundServiceStartNotAllowedException) {
            TermuxResultReceiver.callbacks.remove(requestId)
            Log.w(TAG, "ForegroundServiceStartNotAllowedException starting Termux RunCommandService: ${e.message}")
            StartResult.Failed("Foreground service start not allowed: ${e.message}")
        } catch (e: IllegalStateException) {
            TermuxResultReceiver.callbacks.remove(requestId)
            Log.w(TAG, "IllegalStateException starting Termux RunCommandService: ${e.message}")
            StartResult.Failed(e.message ?: "Unable to start Termux service")
        }
    }

    override fun consumeLastResult(): StartResult? = lastResult.getAndSet(null)

    private fun parseResultIntent(intent: Intent): StartResult? {
        val bundle = intent.getBundleExtra(EXTRA_PLUGIN_RESULT_BUNDLE) ?: return null
        val err = bundle.getInt(EXTRA_RESULT_ERR, Activity.RESULT_OK)
        val errmsg = bundle.getString(EXTRA_RESULT_ERRMSG).orEmpty()
        val stderr = bundle.getString(EXTRA_RESULT_STDERR).orEmpty()
        if (errmsg.contains(ALLOW_EXTERNAL_APPS_TOKEN, ignoreCase = true) ||
            stderr.contains(ALLOW_EXTERNAL_APPS_TOKEN, ignoreCase = true)
        ) {
            Log.w(TAG, "Termux rejected RUN_COMMAND: allow-external-apps is disabled")
            return StartResult.ExternalAppsOff
        }
        if (err > 0 || errmsg.isNotBlank()) {
            val message = errmsg.ifBlank { "Termux error $err" }
            Log.w(TAG, "Termux RUN_COMMAND internal error ($err): $message")
            return StartResult.Failed(message)
        }
        if (bundle.containsKey(EXTRA_RESULT_EXIT_CODE)) {
            val exitCode = bundle.getInt(EXTRA_RESULT_EXIT_CODE, 0)
            if (exitCode != 0) {
                val message = stderr.ifBlank { "Relay exited with code $exitCode" }
                Log.w(TAG, "Termux RUN_COMMAND failed (exitCode=$exitCode): $message")
                return StartResult.Failed(message)
            }
        }
        return null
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
        private const val ALLOW_EXTERNAL_APPS_TOKEN = "allow-external-apps"
        const val TERMUX_PACKAGE = "com.termux"
        const val SERVICE_RUN_COMMAND = "com.termux.app.RunCommandService"
        const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"
        const val PERMISSION_RUN_COMMAND = "com.termux.permission.RUN_COMMAND"
        const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
        const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
        const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
        const val EXTRA_PENDING_INTENT = "com.termux.RUN_COMMAND_PENDING_INTENT"
        const val EXTRA_PLUGIN_RESULT_BUNDLE = "result"
        const val EXTRA_RESULT_ERR = "err"
        const val EXTRA_RESULT_ERRMSG = "errmsg"
        const val EXTRA_RESULT_STDERR = "stderr"
        const val EXTRA_RESULT_EXIT_CODE = "exitCode"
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
        if (closed.get()) return@flow
        coroutineScope {
            // Close the socket immediately on cancellation so blocked readLine() unblocks.
            val closeWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    close()
                }
            }
            try {
                val reader = withContext(io) {
                    if (closed.get()) {
                        null
                    } else {
                        try {
                            BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
                        } catch (e: IOException) {
                            if (closed.get()) null else throw e
                        }
                    }
                } ?: return@coroutineScope

                while (isActive && !closed.get()) {
                    val line = readNextLine(reader) ?: break
                    emit(line)
                }
            } finally {
                closeWatcher.cancel()
                close()
            }
        }
    }

    private suspend fun readNextLine(reader: BufferedReader): String? = withContext(io) {
        if (closed.get()) return@withContext null
        try {
            reader.readLine()
        } catch (e: IOException) {
            if (closed.get()) null else throw e
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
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
) : AgentRelay {
    private val _health = MutableStateFlow(RelayHealth.DOWN)
    val health: StateFlow<RelayHealth> = _health.asStateFlow()

    private val _signedIn = MutableStateFlow<Boolean?>(null)

    /** The relay's last `"signedIn"` (agent login state, from a ping or handshake); null when unknown. */
    val signedIn: StateFlow<Boolean?> = _signedIn.asStateFlow()

    private val connectMutex = Mutex()
    private val healthLock = Any()
    private val connectInFlight = AtomicInteger(0)
    private val healthEpoch = AtomicLong(0L)
    private val warmUpScope = CoroutineScope(SupervisorJob() + io)
    private val warmUpJob = AtomicReference<Job?>(null)

    private sealed interface HandshakeResult {
        data class Ok(val socket: Socket) : HandshakeResult
        data class Refused(val error: String) : HandshakeResult
        data class IoError(val cause: IOException) : HandshakeResult
        data class Fatal(val health: RelayHealth, val cause: Throwable) : HandshakeResult
    }

    override suspend fun connect(agent: String, timeoutMs: Long): Result<AcpTransport> {
        val boundMs = timeoutMs.coerceIn(1L, MAX_CONNECT_TIMEOUT_MS)
        connectInFlight.incrementAndGet()
        try {
            warmUpJob.getAndSet(null)?.cancelAndJoin()
            return connectMutex.withLock {
                connectLocked(agent, boundMs)
            }
        } finally {
            connectInFlight.decrementAndGet()
        }
    }

    private suspend fun connectLocked(agent: String, boundMs: Long): Result<AcpTransport> {
        var startAttempted = false
        val connected = withTimeoutOrNull(boundMs) {
            val token = try {
                withContext(io) { tokens() }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                setHealth(RelayHealth.DOWN)
                return@withTimeoutOrNull Result.failure(t)
            }

            when (val initial = tryHandshake(agent, token, minOf(boundMs, HANDSHAKE_TIMEOUT_MS))) {
                is HandshakeResult.Ok -> {
                    initial.socket.soTimeout = 0
                    setHealth(RelayHealth.READY)
                    return@withTimeoutOrNull Result.success<AcpTransport>(
                        SocketRelayTransport(initial.socket, io),
                    )
                }
                is HandshakeResult.Refused -> {
                    if (initial.error != ERROR_BAD_TOKEN) {
                        setHealth(RelayHealth.DOWN)
                        return@withTimeoutOrNull Result.failure<AcpTransport>(
                            IOException("Relay refused connection: ${initial.error}"),
                        )
                    }
                }
                is HandshakeResult.Fatal -> {
                    setHealth(initial.health)
                    return@withTimeoutOrNull Result.failure<AcpTransport>(initial.cause)
                }
                is HandshakeResult.IoError -> Unit
            }

            setHealth(RelayHealth.STARTING)
            val startResult = try {
                withContext(io) { starter.start(token, port) }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                setHealth(RelayHealth.DOWN)
                return@withTimeoutOrNull Result.failure<AcpTransport>(t)
            }
            mapStartFailure(startResult)?.let { failedHealth ->
                setHealth(failedHealth)
                return@withTimeoutOrNull Result.failure<AcpTransport>(IOException("Relay start failed: $failedHealth"))
            }
            startAttempted = true

            while (currentCoroutineContext().isActive) {
                starter.consumeLastResult()?.let { asyncResult ->
                    mapStartFailure(asyncResult)?.let { failedHealth ->
                        setHealth(failedHealth)
                        return@withTimeoutOrNull Result.failure<AcpTransport>(
                            IOException("Relay start failed: $failedHealth"),
                        )
                    }
                }
                when (val attempt = tryHandshake(agent, token, minOf(boundMs, HANDSHAKE_TIMEOUT_MS))) {
                    is HandshakeResult.Ok -> {
                        attempt.socket.soTimeout = 0
                        setHealth(RelayHealth.READY)
                        return@withTimeoutOrNull Result.success<AcpTransport>(
                            SocketRelayTransport(attempt.socket, io),
                        )
                    }
                    is HandshakeResult.Refused -> {
                        val next = if (attempt.error == ERROR_BAD_TOKEN) RelayHealth.BAD_TOKEN else RelayHealth.DOWN
                        setHealth(next)
                        return@withTimeoutOrNull Result.failure<AcpTransport>(
                            IOException("Relay refused after start: ${attempt.error}"),
                        )
                    }
                    is HandshakeResult.Fatal -> {
                        setHealth(attempt.health)
                        return@withTimeoutOrNull Result.failure<AcpTransport>(attempt.cause)
                    }
                    is HandshakeResult.IoError -> delay(RETRY_DELAY_MS)
                }
            }
            Result.failure(IOException("Relay connection cancelled"))
        }

        return connected ?: run {
            // One-time check of any late Termux result when started and deadline elapsed without a handshake answer.
            val asyncHealth = if (startAttempted) starter.consumeLastResult()?.let(::mapStartFailure) else null
            val finalHealth = asyncHealth ?: RelayHealth.DOWN
            setHealth(finalHealth)
            Result.failure(IOException("Timed out connecting to relay after ${boundMs}ms ($finalHealth)"))
        }
    }

    /**
     * "Reset agent connection": stops the running relay with the OLD token, waits until its port is
     * free, and only then calls [rotate] and starts a relay with the new token.
     *
     * If the old relay can't be stopped (no answer, or still holding the port), the token is NOT
     * rotated, so the working relay keeps working. If the old relay already refuses our token
     * (left over from an older install), the token is rotated anyway and the result is
     * [RelayResetResult.staleRelay]: the owner has to stop that relay in Termux.
     */
    suspend fun resetConnection(agent: String, rotate: () -> String): RelayResetResult {
        connectInFlight.incrementAndGet()
        try {
            warmUpJob.getAndSet(null)?.cancelAndJoin()
            return connectMutex.withLock { resetLocked(agent, rotate) }
        } finally {
            connectInFlight.decrementAndGet()
        }
    }

    private suspend fun resetLocked(agent: String, rotate: () -> String): RelayResetResult {
        val oldToken = try {
            withContext(io) { tokens() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        var stale = false
        if (oldToken != null) {
            val reply = withTimeoutOrNull(SHUTDOWN_TIMEOUT_MS) {
                tryHandshake(agent, oldToken, SHUTDOWN_TIMEOUT_MS, control = CONTROL_SHUTDOWN)
            }
            when (reply) {
                is HandshakeResult.Ok -> {
                    closeQuietly(reply.socket)
                    if (!awaitPortFree()) return keepOldRelay(agent, oldToken)
                }
                is HandshakeResult.Refused ->
                    if (reply.error == ERROR_BAD_TOKEN) stale = true else return keepOldRelay(agent, oldToken)
                is HandshakeResult.Fatal -> {
                    setHealth(reply.health)
                    return RelayResetResult(rotated = false, staleRelay = false, health = reply.health)
                }
                // No answer: fine if nothing is listening, otherwise a hung relay still owns the port.
                is HandshakeResult.IoError, null -> if (portAcceptsConnections()) return keepOldRelay(agent, oldToken)
            }
        }
        withContext(io) { rotate() }
        connectLocked(agent, RESET_CONNECT_TIMEOUT_MS).getOrNull()?.close()
        return RelayResetResult(rotated = true, staleRelay = stale, health = _health.value)
    }

    override fun onConnectionLost() {
        setHealth(RelayHealth.DOWN)
    }

    private suspend fun keepOldRelay(agent: String, oldToken: String): RelayResetResult {
        val health = probeOnce(agent, oldToken, DEFAULT_PROBE_TIMEOUT_MS)
        setHealth(health)
        return RelayResetResult(rotated = false, staleRelay = false, health = health)
    }

    /** Polls until connecting to the relay port is refused, for at most [PORT_RELEASE_TIMEOUT_MS]. */
    private suspend fun awaitPortFree(): Boolean {
        repeat((PORT_RELEASE_TIMEOUT_MS / RETRY_DELAY_MS).toInt()) {
            if (!portAcceptsConnections()) return true
            delay(RETRY_DELAY_MS)
        }
        return !portAcceptsConnections()
    }

    private suspend fun portAcceptsConnections(): Boolean = withContext(io) {
        try {
            sockets.createSocket(LOOPBACK_HOST, port).close()
            true
        } catch (_: IOException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    override suspend fun probe(agent: String, timeoutMs: Long): RelayHealth {
        warmUpJob.getAndSet(null)?.cancelAndJoin()
        val epochBefore = healthEpoch.get()
        val token = try {
            withContext(io) { tokens() }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            updateHealthFromProbe(RelayHealth.DOWN, epochBefore)
            return RelayHealth.DOWN
        }
        val next = probeOnce(agent, token, timeoutMs.coerceAtLeast(1L))
        updateHealthFromProbe(next, epochBefore)
        return next
    }

    /**
     * Refreshes health with a ping, e.g. when Settings resumes. While a start or connect is in
     * flight it just reports the current health, so it never cancels "Start relay".
     */
    suspend fun checkHealth(agent: String): RelayHealth {
        if (connectInFlight.get() > 0 || warmUpJob.get()?.isActive == true) return _health.value
        return probe(agent, DEFAULT_PROBE_TIMEOUT_MS)
    }

    fun warmUp(agent: String) {
        if (connectInFlight.get() > 0) return
        val prevRef = AtomicReference<Job?>(null)
        val job = warmUpScope.launch(start = CoroutineStart.LAZY) {
            prevRef.get()?.join()
            connectMutex.withLock {
                if (connectInFlight.get() > 0) return@withLock
                try {
                    val token = tokens()
                    // "start": the relay also pre-starts agy, so the first turn skips its launch.
                    val initial = probeOnce(agent, token, DEFAULT_PROBE_TIMEOUT_MS, start = true)
                    if (initial == RelayHealth.READY || initial == RelayHealth.NO_PERMISSION) {
                        setHealth(initial)
                        LOG.info("warmUp($agent) -> $initial")
                        return@withLock
                    }
                    setHealth(RelayHealth.STARTING)
                    val startResult = starter.start(token, port)
                    currentCoroutineContext().ensureActive()
                    val failed = mapStartFailure(startResult)
                    if (failed != null) {
                        setHealth(failed)
                        LOG.info("warmUp($agent) -> $failed")
                        return@withLock
                    }
                    val finalHealth = withTimeoutOrNull(WARMUP_TIMEOUT_MS) {
                        while (isActive) {
                            starter.consumeLastResult()?.let { asyncResult ->
                                mapStartFailure(asyncResult)?.let { return@withTimeoutOrNull it }
                            }
                            val h = probeOnce(agent, token, DEFAULT_PROBE_TIMEOUT_MS, start = true)
                            if (h == RelayHealth.READY || h == RelayHealth.BAD_TOKEN || h == RelayHealth.NO_PERMISSION) {
                                return@withTimeoutOrNull h
                            }
                            delay(RETRY_DELAY_MS)
                        }
                        RelayHealth.DOWN
                    } ?: (starter.consumeLastResult()?.let(::mapStartFailure) ?: RelayHealth.DOWN)
                    setHealth(finalHealth)
                    LOG.info("warmUp($agent) -> $finalHealth")
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    LOG.warning("warmUp($agent) failed: ${t.message}")
                    setHealth(RelayHealth.DOWN)
                }
            }
        }
        val previous = warmUpJob.getAndSet(job)
        prevRef.set(previous)
        previous?.cancel()
        job.start()
    }

    private fun setHealth(value: RelayHealth) {
        synchronized(healthLock) {
            healthEpoch.incrementAndGet()
            _health.value = value
        }
    }

    private fun updateHealthFromProbe(value: RelayHealth, expectedEpoch: Long) {
        synchronized(healthLock) {
            if (connectInFlight.get() == 0 && healthEpoch.get() == expectedEpoch) {
                _health.value = value
            }
        }
    }

    /**
     * Health check with the relay's non-attaching `ping`: a plain handshake would attach and evict
     * the client of a running turn (final-review C1).
     */
    private suspend fun probeOnce(agent: String, token: String, timeoutMs: Long, start: Boolean = false): RelayHealth {
        val result = withTimeoutOrNull(timeoutMs) {
            tryHandshake(agent, token, timeoutMs, control = CONTROL_PING, start = start)
        }
        return when (result) {
            is HandshakeResult.Ok -> {
                closeQuietly(result.socket)
                RelayHealth.READY
            }
            is HandshakeResult.Refused -> {
                if (result.error == ERROR_BAD_TOKEN) RelayHealth.BAD_TOKEN else RelayHealth.DOWN
            }
            is HandshakeResult.Fatal -> result.health
            is HandshakeResult.IoError, null -> RelayHealth.DOWN
        }
    }

    private suspend fun tryHandshake(
        agent: String,
        token: String,
        readTimeoutMs: Long,
        control: String? = null,
        /** With [CONTROL_PING]: ask the relay to pre-start the agent process. */
        start: Boolean = false,
    ): HandshakeResult =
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
                        if (control != null) put("control", control)
                        if (start) put("start", true)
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
                            if (control != CONTROL_SHUTDOWN) {
                                _signedIn.value = (obj["signedIn"] as? JsonPrimitive)?.booleanOrNull
                            }
                            HandshakeResult.Ok(socket)
                        } else {
                            val err = (obj["error"] as? JsonPrimitive)?.contentOrNull ?: "refused"
                            closeQuietly(socket)
                            HandshakeResult.Refused(err)
                        }
                    }
                } catch (e: CancellationException) {
                    closeQuietly(socketRef.get())
                    if (!cancelled.get() && cont.isActive) {
                        cont.resumeWithException(e)
                    }
                    throw e
                } catch (e: IOException) {
                    closeQuietly(socketRef.get())
                    HandshakeResult.IoError(e)
                } catch (t: Throwable) {
                    closeQuietly(socketRef.get())
                    val health = if (t is SecurityException) RelayHealth.NO_PERMISSION else RelayHealth.DOWN
                    HandshakeResult.Fatal(health, t)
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
        const val MAX_CONNECT_TIMEOUT_MS = 20_000L
        private const val LOOPBACK_HOST = "127.0.0.1"
        private const val ERROR_BAD_TOKEN = "bad token"
        private const val MAX_HANDSHAKE_BYTES = 4096
        private const val HANDSHAKE_TIMEOUT_MS = 5_000L
        private const val CONTROL_SHUTDOWN = "shutdown"
        private const val CONTROL_PING = "ping"
        private const val SHUTDOWN_TIMEOUT_MS = 1_000L
        private const val PORT_RELEASE_TIMEOUT_MS = 3_000L
        private const val RESET_CONNECT_TIMEOUT_MS = 10_000L
        private const val RETRY_DELAY_MS = 100L
        private const val WARMUP_TIMEOUT_MS = 5_000L
        private val json = Json { ignoreUnknownKeys = true }
        private val LOG: Logger = Logger.getLogger("DracoRelay")
    }
}
