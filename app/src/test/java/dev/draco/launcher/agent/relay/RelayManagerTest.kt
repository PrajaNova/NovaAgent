package dev.draco.launcher.agent.relay

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.LinkedBlockingQueue
import javax.net.SocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
class RelayManagerTest {
    @get:Rule val timeout: Timeout = Timeout(5, TimeUnit.SECONDS)

    private class FakeSocket(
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
        val onStart: (token: String, port: Int) -> Unit = { _, _ -> },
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

    @Test fun probeTimesOutFast() = runTest {
        val starter = FakeStarter()
        val sockets = FakeSocketFactory { _, _ ->
            FakeSocket { _, _ ->
                // Never answers.
            }
        }
        val manager = RelayManager({ "tok-4" }, starter, sockets, port = 8766, io = Dispatchers.IO)

        val health = manager.probe("agy", timeoutMs = 300)

        assertEquals(RelayHealth.DOWN, health)
        assertEquals(RelayHealth.DOWN, manager.health.value)
        assertTrue("Expected virtual time <= 300ms, was $currentTime", currentTime <= 300L)
        assertTrue(sockets.createdSockets.single().isSocketClosed)
        assertEquals(0, starter.calls)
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
}
