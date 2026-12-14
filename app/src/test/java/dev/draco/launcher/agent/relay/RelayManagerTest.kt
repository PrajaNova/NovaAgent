package dev.draco.launcher.agent.relay

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout

@OptIn(ExperimentalCoroutinesApi::class)
class RelayManagerTest {
    @get:Rule val timeout: Timeout = Timeout(5, TimeUnit.SECONDS)

    private class FakeSocket(
        private val onReadEntered: (() -> Unit)? = null,
        private val onLine: (FakeSocket, String) -> Unit,
    ) : Socket() {
        private val incoming = LinkedBlockingQueue<Int>()
        private val writeBuf = ByteArrayOutputStream()
        val sentLines = mutableListOf<String>()
        var isSocketClosed = false
            private set
        var lastSoTimeout: Int = 0
            private set

        fun pushServerLine(line: String) {
            for (b in (line + "\n").toByteArray(Charsets.UTF_8)) {
                incoming.put(b.toInt() and 0xFF)
            }
        }

        fun pushEof() {
            incoming.put(EOF_MARKER)
        }

        override fun setSoTimeout(timeout: Int) {
            lastSoTimeout = timeout
        }

        override fun getSoTimeout(): Int = lastSoTimeout

        override fun getInputStream(): InputStream = object : InputStream() {
            override fun read(): Int {
                onReadEntered?.invoke()
                if (isSocketClosed) throw SocketException("Socket closed")
                val v = incoming.take()
                if (v == CLOSED_MARKER) throw SocketException("Socket closed")
                if (v == EOF_MARKER) return -1
                return v
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val first = read()
                if (first == -1) return -1
                b[off] = first.toByte()
                var count = 1
                while (count < len) {
                    val next = incoming.poll() ?: break
                    if (next == CLOSED_MARKER || next == EOF_MARKER) {
                        incoming.offer(next)
                        break
                    }
                    b[off + count] = next.toByte()
                    count++
                }
                return count
            }
        }

        override fun getOutputStream(): OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                if (isSocketClosed) throw SocketException("Socket closed")
                if (b == '\n'.code) {
                    val line = writeBuf.toString(Charsets.UTF_8.name()).trimEnd('\r')
                    writeBuf.reset()
                    sentLines += line
                    onLine(this@FakeSocket, line)
                } else {
                    writeBuf.write(b)
                }
            }
        }

        override fun close() {
            isSocketClosed = true
            incoming.put(CLOSED_MARKER)
        }

        private companion object {
            const val EOF_MARKER = -1
            const val CLOSED_MARKER = -2
        }
    }

    private class FakeSocketFactory(
        private val onConnect: (host: String, port: Int) -> FakeSocket,
    ) : SocketFactory() {
        val createdSockets = mutableListOf<FakeSocket>()

        override fun createSocket(host: String, port: Int): Socket =
            onConnect(host, port).also { createdSockets += it }

        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            createSocket(host, port)

        override fun createSocket(host: InetAddress, port: Int): Socket =
            createSocket(host.hostAddress ?: "127.0.0.1", port)

        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            createSocket(address.hostAddress ?: "127.0.0.1", port)
    }

    private class FakeStarter(
        var result: StartResult = StartResult.Started,
        var asyncResult: StartResult? = null,
        var onConsumeResult: () -> StartResult? = { null },
        var onStart: (token: String, port: Int) -> Unit = { _, _ -> },
    ) : RelayStarter {
        var calls = 0
            private set
        var lastToken: String? = null
            private set
        var lastPort: Int? = null
            private set

        override fun start(token: String, port: Int): StartResult {
            calls++
            lastToken = token
            lastPort = port
            onStart(token, port)
            return result
        }

        override fun consumeLastResult(): StartResult? =
            asyncResult?.also { asyncResult = null } ?: onConsumeResult()
    }

    @Test fun connectsWhenRelayAlreadyUp() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { host, port ->
            assertEquals("127.0.0.1", host)
            assertEquals(8766, port)
            FakeSocket { sock, line ->
                val hello = Json.parseToJsonElement(line).jsonObject
                assertEquals("tok-1", hello["token"]!!.jsonPrimitive.content)
                assertEquals("agy", hello["agent"]!!.jsonPrimitive.content)
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":true}""")
            }
        }
        val manager = RelayManager({ "tok-1" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isSuccess)
        assertEquals(0, starter.calls)
        assertEquals(RelayHealth.READY, manager.health.value)
        assertEquals(0, sockets.createdSockets.single().lastSoTimeout)
        result.getOrThrow().close()
    }

    @Test fun handshakeSignedInIsExposedElseUnknown() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var reply = """{"ok":true,"agent":"agy","warm":true,"signedIn":true}"""
        val sockets = FakeSocketFactory { _, _ -> FakeSocket { sock, _ -> sock.pushServerLine(reply) } }
        val manager = RelayManager({ "tok-1" }, FakeStarter(), sockets, port = 8766, io = io)
        assertEquals(null, manager.signedIn.value)

        manager.connect("agy", timeoutMs = 5_000).getOrThrow().close()
        assertEquals(true, manager.signedIn.value)

        reply = """{"ok":true,"agent":"agy","warm":true}"""
        manager.connect("agy", timeoutMs = 5_000).getOrThrow().close()
        assertEquals(null, manager.signedIn.value)
    }

    @Test fun startsRelayOnceWhenDown() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var relayUp = false
        val starter = FakeStarter { _, _ -> relayUp = true }
        val sockets = FakeSocketFactory { _, _ ->
            if (!relayUp) throw ConnectException("Connection refused")
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":false}""")
            }
        }
        val manager = RelayManager({ "tok-2" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isSuccess)
        assertEquals(1, starter.calls)
        assertEquals("tok-2", starter.lastToken)
        assertEquals(8766, starter.lastPort)
        assertEquals(RelayHealth.READY, manager.health.value)
        result.getOrThrow().close()
    }

    @Test fun badTokenAfterStartIsReported() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { _, _ ->
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":false,"error":"bad token"}""")
                sock.pushEof()
            }
        }
        val manager = RelayManager({ "tok-3" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isFailure)
        assertEquals(1, starter.calls)
        assertEquals(2, sockets.createdSockets.size)
        assertEquals(RelayHealth.BAD_TOKEN, manager.health.value)
    }

    // ---- Task 6 fix round 1: reset agent connection ----

    /** A relay on the port that answers with [token] and exits on a shutdown hello. */
    /** Behaves like draco_relay.py: a plain hello attaches and evicts the previous client; a ping never does. */
    private class FakeRelayProcess(var token: String, var obeysShutdown: Boolean = true) {
        @Volatile var running = true
        val events = mutableListOf<String>()
        @Volatile var attached: FakeSocket? = null
        var signedIn: String = "true"

        fun socket(): FakeSocket {
            if (!running) throw ConnectException("Connection refused")
            return FakeSocket { sock, line ->
                if (sock.sentLines.size > 1) return@FakeSocket // ACP traffic after the hello
                val hello = Json.parseToJsonElement(line).jsonObject
                val good = hello["token"]!!.jsonPrimitive.content == token
                val control = hello["control"]?.jsonPrimitive?.content
                when {
                    !good -> sock.pushServerLine("""{"ok":false,"error":"bad token"}""")
                    control == "shutdown" -> {
                        synchronized(events) { events += "shutdown:${hello["token"]!!.jsonPrimitive.content}" }
                        sock.pushServerLine("""{"ok":true,"shutdown":true}""")
                        if (obeysShutdown) running = false
                    }
                    control == "ping" -> {
                        val start = hello["start"]?.jsonPrimitive?.content == "true"
                        synchronized(events) { events += if (start) "ping+start" else "ping" }
                        sock.pushServerLine("""{"ok":true,"warm":true,"signedIn":$signedIn}""")
                    }
                    else -> {
                        synchronized(events) { events += "attach" }
                        attached?.pushEof()
                        attached = sock
                        sock.pushServerLine("""{"ok":true,"agent":"agy","warm":true}""")
                    }
                }
            }
        }
    }

    @Test fun probeAndWarmUpUsePingAndNeverEvictTheLiveClient() = runBlocking {
        val relay = FakeRelayProcess("tok")
        val starter = FakeStarter()
        val manager = RelayManager({ "tok" }, starter, FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = Dispatchers.IO)

        val transport = manager.connect("agy", timeoutMs = 2_000).getOrThrow()
        val live = relay.attached!!

        assertEquals(RelayHealth.READY, manager.probe("agy", timeoutMs = 1_000))
        manager.warmUp("agy")
        var waited = 0
        while (synchronized(relay.events) { relay.events.size } < 3 && waited < 2_000) {
            delay(10)
            waited += 10
        }

        // A probe only checks; the warm-up also pre-starts agy. Neither attaches.
        assertEquals(listOf("attach", "ping", "ping+start"), synchronized(relay.events) { relay.events.toList() })
        assertTrue(relay.attached === live)
        assertFalse(live.isSocketClosed)
        assertEquals(0, starter.calls)
        // The streaming turn's transport still works.
        transport.send("""{"jsonrpc":"2.0","id":1,"method":"stats"}""")
        assertEquals("""{"jsonrpc":"2.0","id":1,"method":"stats"}""", live.sentLines.last())
        transport.close()
    }

    @Test fun pingReportsSignedIn() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val relay = FakeRelayProcess("tok")
        val manager = RelayManager({ "tok" }, FakeStarter(), FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)
        assertEquals(null, manager.signedIn.value)
        manager.probe("agy", timeoutMs = 1_000)
        assertEquals(true, manager.signedIn.value)
        relay.signedIn = "false"
        manager.probe("agy", timeoutMs = 1_000)
        assertEquals(false, manager.signedIn.value)
        relay.signedIn = "null"
        manager.probe("agy", timeoutMs = 1_000)
        assertEquals(null, manager.signedIn.value)
    }

    @Test fun checkHealthPingsButLeavesAnInFlightWarmUpAlone() = runBlocking {
        val inStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        var relayUp = false
        val starter = FakeStarter { _, _ ->
            inStart.countDown()
            releaseStart.await(2, TimeUnit.SECONDS)
            relayUp = true
        }
        val relay = FakeRelayProcess("tok")
        val sockets = FakeSocketFactory { _, _ ->
            if (!relayUp) throw ConnectException("Connection refused")
            relay.socket()
        }
        val manager = RelayManager({ "tok" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        // Settings resumed while nothing runs: a ping refreshes health.
        assertEquals(RelayHealth.DOWN, manager.checkHealth("agy"))
        manager.warmUp("agy")
        assertTrue(inStart.await(2, TimeUnit.SECONDS))
        // Resumed during Start relay: report the current state, don't cancel the start.
        assertEquals(RelayHealth.STARTING, manager.checkHealth("agy"))
        releaseStart.countDown()
        var waited = 0
        while (manager.health.value != RelayHealth.READY && waited < 2_000) {
            delay(10)
            waited += 10
        }
        assertEquals(RelayHealth.READY, manager.health.value)
        assertEquals(RelayHealth.READY, manager.checkHealth("agy"))
        assertEquals(listOf("ping+start", "ping"), synchronized(relay.events) { relay.events.toList() })
    }

    @Test fun connectionLostMarksHealthDown() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val relay = FakeRelayProcess("tok")
        val manager = RelayManager({ "tok" }, FakeStarter(), FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)
        manager.connect("agy", timeoutMs = 1_000).getOrThrow().close()
        assertEquals(RelayHealth.READY, manager.health.value)
        manager.onConnectionLost()
        assertEquals(RelayHealth.DOWN, manager.health.value)
    }

    @Test fun resetShutsDownOldRelayThenRotatesThenStarts() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val relay = FakeRelayProcess("old")
        var current = "old"
        val starter = FakeStarter { tok, _ ->
            synchronized(relay.events) { relay.events += "start:$tok" }
            relay.token = tok
            relay.running = true
        }
        val manager = RelayManager({ current }, starter, FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)

        val result = manager.resetConnection("agy") {
            synchronized(relay.events) { relay.events += "rotate" }
            current = "new"
            "new"
        }

        assertEquals(listOf("shutdown:old", "rotate", "start:new", "attach"), relay.events)
        assertTrue(result.rotated)
        assertEquals(RelayHealth.READY, result.health)
        assertEquals(RelayHealth.READY, manager.health.value)
    }

    @Test fun resetWithNoRelayRunningRotatesAndStarts() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val relay = FakeRelayProcess("old").apply { running = false }
        var current = "old"
        val starter = FakeStarter { tok, _ ->
            relay.token = tok
            relay.running = true
        }
        val manager = RelayManager({ current }, starter, FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)

        val result = manager.resetConnection("agy") { current = "new"; "new" }

        assertTrue(result.rotated)
        assertEquals("new", starter.lastToken)
        assertEquals(RelayHealth.READY, result.health)
    }

    @Test fun resetWhenOldRelayDoesNotExitKeepsToken() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val relay = FakeRelayProcess("old", obeysShutdown = false)
        var rotated = false
        val starter = FakeStarter()
        val manager = RelayManager({ "old" }, starter, FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)

        val result = manager.resetConnection("agy") { rotated = true; "new" }

        assertFalse(rotated)
        assertFalse(result.rotated)
        assertFalse(result.staleRelay)
        assertEquals(0, starter.calls)
        // The old relay still works with the old token.
        assertEquals(RelayHealth.READY, manager.health.value)
    }

    @Test fun resetWithStaleRelayRotatesAndReportsBadToken() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        // A relay from an older install: our token is already wrong and it won't exit.
        val relay = FakeRelayProcess("ancient")
        var current = "old"
        val starter = FakeStarter()
        val manager = RelayManager({ current }, starter, FakeSocketFactory { _, _ -> relay.socket() }, port = 8766, io = io)

        val result = manager.resetConnection("agy") { current = "new"; "new" }

        assertTrue(result.rotated)
        assertTrue(result.staleRelay)
        assertEquals(RelayHealth.BAD_TOKEN, result.health)
        assertEquals(RelayHealth.BAD_TOKEN, manager.health.value)
    }

    private fun TestScope.awaitLatch(latch: CountDownLatch) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (latch.count > 0 && System.nanoTime() < deadline) {
            runCurrent()
            if (latch.count > 0) Thread.sleep(5)
        }
        assertEquals("Latch timed out", 0L, latch.count)
    }

    @Test fun probeTimesOutFast() = runTest {
        val ioExecutor = Executors.newSingleThreadExecutor()
        val io = ioExecutor.asCoroutineDispatcher()
        try {
            val readEntered = CountDownLatch(1)
            val starter = FakeStarter()
            val sockets = FakeSocketFactory { _, _ ->
                FakeSocket(onReadEntered = { readEntered.countDown() }) { _, _ ->
                    // Never answers.
                }
            }
            val manager = RelayManager({ "tok-4" }, starter, sockets, port = 8766, io = io)

            val probeJob = async { manager.probe("agy", timeoutMs = 300) }
            awaitLatch(readEntered)

            advanceTimeBy(300)
            runCurrent()
            val health = probeJob.await()

            assertEquals(RelayHealth.DOWN, health)
            assertEquals(RelayHealth.DOWN, manager.health.value)
            assertEquals(300L, currentTime)
            assertTrue(sockets.createdSockets.single().isSocketClosed)
            assertEquals(0, starter.calls)
        } finally {
            ioExecutor.shutdownNow()
        }
    }

    @Test fun notInstalledMapsHealth() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter(StartResult.NotInstalled)
        val sockets = FakeSocketFactory { _, _ ->
            throw ConnectException("Connection refused")
        }
        val manager = RelayManager({ "tok-5" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isFailure)
        assertEquals(1, starter.calls)
        assertEquals(RelayHealth.NOT_INSTALLED, manager.health.value)
    }

    @Test fun tokenStableAcrossCalls() = runTest {
        var currentToken = "a".repeat(64)
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { _, _ ->
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":true}""")
            }
        }
        val manager = RelayManager({ currentToken }, starter, sockets, port = 8766, io = StandardTestDispatcher(testScheduler))

        manager.connect("agy", 1_000).getOrThrow().close()
        manager.connect("agy", 1_000).getOrThrow().close()
        assertEquals(sockets.createdSockets[0].sentLines[0], sockets.createdSockets[1].sentLines[0])

        currentToken = "b".repeat(64)
        manager.connect("agy", 1_000).getOrThrow().close()
        assertNotEquals(sockets.createdSockets[0].sentLines[0], sockets.createdSockets[2].sentLines[0])
    }

    @Test fun socketRelayTransportSendsAndReceivesLines() = runTest {
        lateinit var sock: FakeSocket
        sock = FakeSocket { s, line ->
            s.pushServerLine("""{"echo":$line}""")
        }
        val transport = SocketRelayTransport(sock, StandardTestDispatcher(testScheduler))

        transport.send("""{"id":1}""")
        val received = transport.incoming.take(1).toList()

        assertEquals(listOf("""{"echo":{"id":1}}"""), received)
        assertEquals(listOf("""{"id":1}"""), sock.sentLines)

        transport.close()
        assertTrue(sock.isSocketClosed)
        val failedSend = runCatching { transport.send("""{"id":2}""") }
        assertTrue(failedSend.exceptionOrNull() is IOException)
    }

    @Test fun oldTokenRecoveredByRestart() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var serverToken = "old-token"
        val starter = FakeStarter { token, _ -> serverToken = token }
        val sockets = FakeSocketFactory { _, _ ->
            FakeSocket { sock, line ->
                val hello = Json.parseToJsonElement(line).jsonObject
                if (hello["token"]!!.jsonPrimitive.content == serverToken) {
                    sock.pushServerLine("""{"ok":true,"agent":"agy","warm":false}""")
                } else {
                    sock.pushServerLine("""{"ok":false,"error":"bad token"}""")
                    sock.pushEof()
                }
            }
        }
        val manager = RelayManager({ "new-token" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isSuccess)
        assertEquals(1, starter.calls)
        assertEquals(RelayHealth.READY, manager.health.value)
        result.getOrThrow().close()
    }

    @Test fun connectTimesOutWhenRelayStaysDown() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter(StartResult.Started)
        val sockets = FakeSocketFactory { _, _ -> throw ConnectException("Connection refused") }
        val manager = RelayManager({ "tok-timeout" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 250)

        assertTrue(result.isFailure)
        assertEquals(1, starter.calls)
        assertEquals(RelayHealth.DOWN, manager.health.value)
    }

    @Test fun starterFailuresMapToHealth() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val sockets = FakeSocketFactory { _, _ -> throw ConnectException("Connection refused") }
        val starter = FakeStarter(StartResult.NoPermission)
        val manager = RelayManager({ "tok-perm" }, starter, sockets, port = 8766, io = io)

        assertTrue(manager.connect("agy", timeoutMs = 500).isFailure)
        assertEquals(RelayHealth.NO_PERMISSION, manager.health.value)

        starter.result = StartResult.ExternalAppsOff
        assertTrue(manager.connect("agy", timeoutMs = 500).isFailure)
        assertEquals(RelayHealth.EXTERNAL_APPS_OFF, manager.health.value)
    }

    @Test fun socketRelayTransportCancelUnblocksBlockedReader() = kotlinx.coroutines.runBlocking {
        val sock = FakeSocket { _, _ -> }
        val transport = SocketRelayTransport(sock, Dispatchers.IO)

        val job = launch {
            transport.incoming.collect { }
        }
        delay(50)
        job.cancel()
        job.join()

        assertTrue(sock.isSocketClosed)
    }

    @Test fun warmUpStartsAndProbesToReady() = kotlinx.coroutines.runBlocking {
        var relayUp = false
        val starter = FakeStarter { _, _ -> relayUp = true }
        val sockets = FakeSocketFactory { _, _ ->
            if (!relayUp) throw ConnectException("Connection refused")
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":false}""")
            }
        }
        val manager = RelayManager({ "tok-warm" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        manager.warmUp("agy")
        var waitedMs = 0
        while (manager.health.value != RelayHealth.READY && waitedMs < 2_000) {
            delay(20)
            waitedMs += 20
        }

        assertEquals(RelayHealth.READY, manager.health.value)
        assertEquals(1, starter.calls)
    }

    @Test fun connectCapsTotalWaitAtTwentySeconds() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter(StartResult.Started)
        val sockets = FakeSocketFactory { _, _ -> throw ConnectException("Connection refused") }
        val manager = RelayManager({ "tok-cap" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 60_000)

        assertTrue(result.isFailure)
        assertEquals(20_000L, currentTime)
        assertEquals(1, starter.calls)
        assertEquals(RelayHealth.DOWN, manager.health.value)
    }

    @Test fun connectSharesSingleDeadlineAcrossInitialHandshakeStartAndRetries() = runTest {
        val ioExecutor = Executors.newSingleThreadExecutor()
        val io = ioExecutor.asCoroutineDispatcher()
        try {
            val initialReadEntered = CountDownLatch(1)
            val startCalled = CountDownLatch(1)
            val attemptCount = AtomicInteger(0)
            val starter = FakeStarter(StartResult.Started).apply {
                onStart = { _, _ -> startCalled.countDown() }
            }
            val sockets = FakeSocketFactory { _, _ ->
                if (attemptCount.incrementAndGet() == 1) {
                    FakeSocket(onReadEntered = { initialReadEntered.countDown() }) { _, _ -> }
                } else {
                    throw ConnectException("Connection refused")
                }
            }
            val manager = RelayManager({ "tok-deadline" }, starter, sockets, port = 8766, io = io)

            val connectJob = async { manager.connect("agy", timeoutMs = 250) }
            awaitLatch(initialReadEntered)

            // Burn 150ms in initial handshake, then close initial socket with EOF so starter + retries run.
            advanceTimeBy(150)
            sockets.createdSockets.single().pushEof()
            awaitLatch(startCalled)
            advanceTimeBy(100)
            runCurrent()

            val result = connectJob.await()
            assertTrue(result.isFailure)
            assertEquals(250L, currentTime)
            assertEquals(1, starter.calls)
            assertEquals(RelayHealth.DOWN, manager.health.value)
        } finally {
            ioExecutor.shutdownNow()
        }
    }

    @Test fun connectMapsAsyncExternalAppsOffFromStarterResult() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter(StartResult.Started).apply {
            onStart = { _, _ -> asyncResult = StartResult.ExternalAppsOff }
        }
        val sockets = FakeSocketFactory { _, _ -> throw ConnectException("Connection refused") }
        val manager = RelayManager({ "tok-ext" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isFailure)
        assertEquals(1, starter.calls)
        assertEquals(RelayHealth.EXTERNAL_APPS_OFF, manager.health.value)
        assertTrue("Expected early exit before full timeout, was $currentTime", currentTime < 5_000L)
    }

    @Test fun connectChecksStarterResultOnceAtDeadlineWhenRelayNeverAnswers() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        var deliverAtDeadline = false
        val starter = FakeStarter(
            result = StartResult.Started,
            onConsumeResult = {
                if (deliverAtDeadline) StartResult.ExternalAppsOff else null
            },
        )
        val sockets = FakeSocketFactory { _, _ -> throw ConnectException("Connection refused") }
        val manager = RelayManager({ "tok-deadline-ext" }, starter, sockets, port = 8766, io = io)

        val job = async { manager.connect("agy", timeoutMs = 250) }
        advanceTimeBy(250)
        deliverAtDeadline = true
        runCurrent()

        val result = job.await()
        assertTrue(result.isFailure)
        assertEquals(RelayHealth.EXTERNAL_APPS_OFF, manager.health.value)
    }

    @Test fun warmUpAndConnectSerializeAndJoinBeforeConnectProceeds() = runBlocking {
        val inStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        val concurrentStartDetected = AtomicBoolean(false)
        val activeStarts = AtomicInteger(0)
        var relayUp = false
        val starter = object : RelayStarter {
            var calls = 0
            override fun start(token: String, port: Int): StartResult {
                calls++
                if (activeStarts.incrementAndGet() > 1) concurrentStartDetected.set(true)
                try {
                    if (calls == 1) {
                        inStart.countDown()
                        releaseStart.await(2, TimeUnit.SECONDS)
                    }
                    relayUp = true
                    return StartResult.Started
                } finally {
                    activeStarts.decrementAndGet()
                }
            }
        }
        val sockets = FakeSocketFactory { _, _ ->
            if (!relayUp) throw ConnectException("Connection refused")
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":false}""")
            }
        }
        val manager = RelayManager({ "tok-race" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        manager.warmUp("agy")
        assertTrue(inStart.await(2, TimeUnit.SECONDS))

        val connectDeferred = async { manager.connect("agy", timeoutMs = 2_000) }
        delay(50)
        // connect must have waited for warmUp's start to finish before proceeding.
        assertEquals(1, starter.calls)

        releaseStart.countDown()
        val result = connectDeferred.await()

        assertTrue(result.isSuccess)
        assertTrue(!concurrentStartDetected.get())
        assertEquals(RelayHealth.READY, manager.health.value)
        result.getOrThrow().close()
    }

    @Test fun probeDoesNotOverwriteStartingSetByInFlightConnect() = runBlocking {
        val retryReadEntered = CountDownLatch(1)
        var started = false
        val attempt = AtomicInteger(0)
        val starter = FakeStarter { _, _ -> started = true }
        val sockets = FakeSocketFactory { _, _ ->
            val idx = attempt.incrementAndGet()
            if (!started) throw ConnectException("Connection refused")
            if (idx == 2) {
                // Connect's retry socket: blocks after signalling entry so connect stays in STARTING.
                FakeSocket(onReadEntered = { retryReadEntered.countDown() }) { _, _ -> }
            } else {
                // Probe's socket (or subsequent connect retry): fails immediately.
                throw ConnectException("Connection refused")
            }
        }
        val manager = RelayManager({ "tok-probe-race" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        val connectJob = launch(Dispatchers.IO) { manager.connect("agy", timeoutMs = 2_000) }
        assertTrue(retryReadEntered.await(2, TimeUnit.SECONDS))
        assertEquals(RelayHealth.STARTING, manager.health.value)

        val probeObserved = manager.probe("agy", timeoutMs = 50)
        assertEquals(RelayHealth.DOWN, probeObserved)
        assertEquals(RelayHealth.STARTING, manager.health.value)

        connectJob.cancel()
        connectJob.join()
    }

    @Test fun probeCancelsAndJoinsInFlightWarmUp() = runBlocking {
        val inStart = CountDownLatch(1)
        val releaseStart = CountDownLatch(1)
        var relayUp = false
        val starter = FakeStarter { _, _ ->
            inStart.countDown()
            releaseStart.await(2, TimeUnit.SECONDS)
            relayUp = true
        }
        val sockets = FakeSocketFactory { _, _ ->
            if (!relayUp) throw ConnectException("Connection refused")
            FakeSocket { sock, _ ->
                sock.pushServerLine("""{"ok":true,"agent":"agy","warm":true}""")
            }
        }
        val manager = RelayManager({ "tok-probe-warm" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        manager.warmUp("agy")
        assertTrue(inStart.await(2, TimeUnit.SECONDS))

        val probeDeferred = async { manager.probe("agy", timeoutMs = 300) }
        delay(40)
        releaseStart.countDown()
        val observed = probeDeferred.await()

        assertEquals(RelayHealth.READY, observed)
        assertEquals(RelayHealth.READY, manager.health.value)
    }

    @Test fun tryHandshakeSecurityExceptionFailsPromptlyAndClosesSocket() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { _, _ -> throw SecurityException("socket denied") }
        val manager = RelayManager({ "tok-sec" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertEquals(0, starter.calls)
        assertEquals(0L, currentTime)
        assertEquals(RelayHealth.NO_PERMISSION, manager.health.value)
    }

    @Test fun tryHandshakeNonIoExceptionAfterCreateClosesSocketAndFailsPromptly() = runTest {
        val io = StandardTestDispatcher(testScheduler)
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { _, _ ->
            FakeSocket { _, _ ->
                throw IllegalStateException("unexpected failure")
            }
        }
        val manager = RelayManager({ "tok-ise" }, starter, sockets, port = 8766, io = io)

        val result = manager.connect("agy", timeoutMs = 5_000)

        assertTrue(result.isFailure)
        assertEquals(0, starter.calls)
        assertEquals(0L, currentTime)
        assertEquals(RelayHealth.DOWN, manager.health.value)
        assertTrue(sockets.createdSockets.single().isSocketClosed)
    }

    @Test fun socketRelayTransportCloseBeforeReadDoesNotHang() = runTest {
        val sock = FakeSocket { _, _ -> }
        val transport = SocketRelayTransport(sock, StandardTestDispatcher(testScheduler))

        transport.close()
        val lines = transport.incoming.toList()

        assertEquals(emptyList<String>(), lines)
        assertTrue(sock.isSocketClosed)
    }
}
