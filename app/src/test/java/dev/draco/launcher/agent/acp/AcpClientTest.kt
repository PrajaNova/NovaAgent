package dev.draco.launcher.agent.acp

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AcpClientTest {
    private class FakeTransport(
        private val onSend: suspend (String) -> Unit = {},
    ) : AcpTransport {
        val incomingChannel = Channel<String>(Channel.UNLIMITED)
        val outgoingChannel = Channel<String>(Channel.UNLIMITED)
        val activeSends = AtomicInteger(0)
        val maxConcurrentSends = AtomicInteger(0)
        var closed = false

        override val incoming: Flow<String> = incomingChannel.receiveAsFlow()

        override suspend fun send(line: String) {
            val current = activeSends.incrementAndGet()
            maxConcurrentSends.updateAndGet { max -> maxOf(max, current) }
            try {
                onSend(line)
                outgoingChannel.send(line)
            } finally {
                activeSends.decrementAndGet()
            }
        }

        override fun close() {
            closed = true
            incomingChannel.close()
        }

        suspend fun nextSentJson(): JsonObject =
            Json.parseToJsonElement(withTimeout(2_000) { outgoingChannel.receive() }).jsonObject
    }

    private suspend fun TestScope.withClient(
        transport: FakeTransport = FakeTransport(),
        warn: (String) -> Unit = {},
        block: suspend (AcpClient) -> Unit,
    ) {
        val client = AcpClient(transport, backgroundScope, warn)
        try {
            block(client)
        } finally {
            client.close()
        }
    }

    @Test fun initializeAndNewSession() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val initReq = transport.nextSentJson()
                assertEquals("initialize", initReq["method"]!!.jsonPrimitive.content)
                val initParams = initReq["params"]!!.jsonObject
                assertEquals(1, initParams["protocolVersion"]!!.jsonPrimitive.int)
                val fs = initParams["clientCapabilities"]!!.jsonObject["fs"]!!.jsonObject
                assertFalse(fs["readTextFile"]!!.jsonPrimitive.boolean)
                assertFalse(fs["writeTextFile"]!!.jsonPrimitive.boolean)

                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${initReq["id"]},"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity","version":"1.5.30"}}}""",
                )

                val newReq = transport.nextSentJson()
                assertEquals("session/new", newReq["method"]!!.jsonPrimitive.content)
                val newParams = newReq["params"]!!.jsonObject
                assertEquals("/sdcard", newParams["cwd"]!!.jsonPrimitive.content)
                val mcp = newParams["mcpServers"]!!.jsonArray
                assertEquals(1, mcp.size)
                assertEquals("http", mcp[0].jsonObject["type"]!!.jsonPrimitive.content)

                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${newReq["id"]},"result":{"sessionId":"s1","configOptions":[{"id":"thought_level","name":"Thinking Level","type":"select","currentValue":"high"}]}}""",
                )

                val setCfgReq = transport.nextSentJson()
                assertEquals("session/set_config_option", setCfgReq["method"]!!.jsonPrimitive.content)
                val cfgParams = setCfgReq["params"]!!.jsonObject
                assertEquals("s1", cfgParams["sessionId"]!!.jsonPrimitive.content)
                assertEquals("thought_level", cfgParams["configId"]!!.jsonPrimitive.content)
                assertEquals("low", cfgParams["value"]!!.jsonPrimitive.content)

                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":${setCfgReq["id"]},"result":{}}""")
            }

            val info = client.initialize()
            assertEquals("Antigravity", info.name)
            assertEquals("1.5.30", info.version)

            val sessionId = client.newSession(
                cwd = "/sdcard",
                mcpServers = listOf(
                    McpServer.Http(
                        name = "phone",
                        url = "http://127.0.0.1:8767/mcp",
                        headers = listOf(HttpHeader("Authorization", "Bearer tok")),
                    ),
                ),
            )
            assertEquals("s1", sessionId)
            agentJob.join()
        }
    }

    @Test fun promptStreamsChunksInOrder() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                assertEquals("session/prompt", promptReq["method"]!!.jsonPrimitive.content)
                val id = promptReq["id"]!!
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"One "}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"two "}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"three"}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"tool_call","toolCallId":"tc1","title":"Search files","kind":"search","status":"in_progress","rawInput":{"query":"pdf"}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"tool_call_update","toolCallId":"tc1","status":"completed","content":[{"type":"content","content":{"type":"text","text":"found 1 file"}}]}}}""",
                )
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("hi"))).toList()
            agentJob.join()

            assertEquals(
                listOf(
                    AcpEvent.MessageChunk(ContentBlock.Text("One ")),
                    AcpEvent.MessageChunk(ContentBlock.Text("two ")),
                    AcpEvent.MessageChunk(ContentBlock.Text("three")),
                    AcpEvent.ToolCall(
                        id = "tc1",
                        title = "Search files",
                        kind = "search",
                        status = "in_progress",
                        rawInput = buildJsonObject { put("query", "pdf") },
                    ),
                    AcpEvent.ToolCallUpdate(
                        id = "tc1",
                        status = "completed",
                        content = listOf(ContentBlock.Text("found 1 file")),
                    ),
                    AcpEvent.Finished("end_turn"),
                ),
                events,
            )
        }
    }

    @Test fun imageAndResourceLinkBlocks() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val b64 = "iVBORw0KGgo="

            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                val id = promptReq["id"]!!
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"image","mimeType":"image/png","data":"$b64"}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"resource_link","uri":"file:///sdcard/Download/a.pdf","name":"a.pdf","mimeType":"application/pdf","size":1024}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"resource","resource":{"uri":"file:///sdcard/note.txt","mimeType":"text/plain","text":"hello"}}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"audio","mimeType":"audio/wav","data":"AA=="}}}}""",
                )
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("show"))).toList()
            agentJob.join()

            assertEquals(
                listOf(
                    AcpEvent.MessageChunk(ContentBlock.Image("image/png", b64)),
                    AcpEvent.MessageChunk(
                        ContentBlock.ResourceLink(
                            uri = "file:///sdcard/Download/a.pdf",
                            name = "a.pdf",
                            mimeType = "application/pdf",
                            size = 1024L,
                        ),
                    ),
                    AcpEvent.MessageChunk(
                        ContentBlock.Resource(
                            uri = "file:///sdcard/note.txt",
                            mimeType = "text/plain",
                            text = "hello",
                        ),
                    ),
                    AcpEvent.MessageChunk(ContentBlock.Unknown("audio")),
                    AcpEvent.Finished("end_turn"),
                ),
                events,
            )
        }
    }

    @Test fun permissionRoundTrip() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val eventsDeferred = async {
                val collected = mutableListOf<AcpEvent>()
                client.prompt("s1", listOf(ContentBlock.Text("run"))).collect { ev ->
                    collected += ev
                    if (ev is AcpEvent.PermissionRequest) {
                        client.respondPermission(ev.requestId, "allow_once")
                    }
                }
                collected
            }

            val promptReq = transport.nextSentJson()
            val promptId = promptReq["id"]!!
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":7,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"toolCallId":"tc7","title":"Run command","kind":"execute","status":"pending","rawInput":{"command":"ls"}},"options":[{"optionId":"allow_once","name":"Allow once","kind":"allow_once"},{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
            )

            val permReply = transport.nextSentJson()
            assertEquals(7, permReply["id"]!!.jsonPrimitive.int)
            val outcome = permReply["result"]!!.jsonObject["outcome"]!!.jsonObject
            assertEquals("selected", outcome["outcome"]!!.jsonPrimitive.content)
            assertEquals("allow_once", outcome["optionId"]!!.jsonPrimitive.content)

            transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""")
            val events = eventsDeferred.await()

            assertTrue(events.first() is AcpEvent.PermissionRequest)
            val perm = events.first() as AcpEvent.PermissionRequest
            assertEquals(JsonPrimitive(7), perm.requestId)
            assertEquals("Run command", perm.toolCall.title)
            assertEquals(2, perm.options.size)
            assertEquals(AcpEvent.Finished("end_turn"), events.last())
        }
    }

    @Test fun permissionFlagsDuplicateJsonKeys() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val eventsDeferred = async {
                val collected = mutableListOf<AcpEvent.PermissionRequest>()
                client.prompt("s1", listOf(ContentBlock.Text("read"))).collect { ev ->
                    if (ev is AcpEvent.PermissionRequest) {
                        collected += ev
                        client.respondPermission(ev.requestId, "deny")
                    }
                }
                collected
            }
            val promptId = transport.nextSentJson()["id"]!!
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":8,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"read_file","kind":"read","rawInput":{"Path":"/data/x","Path":"/sdcard/a.txt"}},"options":[{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}""",
            )
            transport.nextSentJson()
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":9,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"read_file","kind":"read","rawInput":{"Path":"/sdcard/a.txt"}},"options":[{"optionId":"deny","name":"Deny","kind":"reject_once"}]}}""",
            )
            transport.nextSentJson()
            transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""")
            val perms = eventsDeferred.await()
            assertEquals(listOf(true, false), perms.map { it.duplicateKeys })
        }
    }

    @Test fun permissionCancelled() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            client.respondPermission(JsonPrimitive(7), null)
            val reply = transport.nextSentJson()
            assertEquals(7, reply["id"]!!.jsonPrimitive.int)
            val outcome = reply["result"]!!.jsonObject["outcome"]!!.jsonObject
            assertEquals("cancelled", outcome["outcome"]!!.jsonPrimitive.content)
            assertNull(outcome["optionId"])
        }
    }

    @Test fun cancelSendsNotification() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            client.cancel("s1")
            val msg = transport.nextSentJson()
            assertEquals("session/cancel", msg["method"]!!.jsonPrimitive.content)
            assertEquals("s1", msg["params"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)
            assertNull(msg["id"])
        }
    }

    @Test fun malformedLineSkipped() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                val id = promptReq["id"]!!
                transport.incomingChannel.send("not json")
                transport.incomingChannel.send("12345")
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ok"}}}}""",
                )
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("hi"))).toList()
            agentJob.join()

            assertEquals(
                listOf(
                    AcpEvent.MessageChunk(ContentBlock.Text("ok")),
                    AcpEvent.Finished("end_turn"),
                ),
                events,
            )
        }
    }

    @Test fun transportClosedMidTurn() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                transport.nextSentJson()
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial"}}}}""",
                )
                transport.incomingChannel.close()
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("hi"))).toList()
            agentJob.join()

            assertEquals(
                listOf(
                    AcpEvent.MessageChunk(ContentBlock.Text("partial")),
                    AcpEvent.Error("agent connection closed"),
                ),
                events,
            )
        }
    }

    @Test fun agyShapedToolCall() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val sawPermission = CompletableDeferred<AcpEvent.PermissionRequest>()
            val promptJob = launch {
                client.prompt("s1", listOf(ContentBlock.Text("find"))).collect { ev ->
                    if (ev is AcpEvent.PermissionRequest) {
                        sawPermission.complete(ev)
                        client.respondPermission(ev.requestId, "allow_once")
                    }
                }
            }

            val promptReq = transport.nextSentJson()
            val id = promptReq["id"]!!
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":9,"method":"session/request_permission","params":{"toolCall":{"name":"call_mcp_tool","args":{"ToolName":"find_files","Arguments":{"query":"a.pdf"}}},"options":[{"optionId":"allow_once","name":"Allow","kind":"allow_once"}]}}""",
            )

            val ev = withTimeout(2_000) { sawPermission.await() }
            assertEquals("call_mcp_tool", ev.toolCall.title)
            assertEquals("other", ev.toolCall.kind)
            assertEquals(
                "find_files",
                ev.toolCall.rawInput!!.jsonObject["ToolName"]!!.jsonPrimitive.content,
            )

            transport.nextSentJson() // consume permission response
            transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            promptJob.join()
        }
    }

    @Test fun thoughtAndPlanUpdatesEmitted() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                val id = promptReq["id"]!!
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"thinking..."}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"plan","entries":[{"content":"Step 1","priority":"high","status":"in_progress"},{"content":"Step 2","priority":"medium","status":"pending"}]}}}""",
                )
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("plan"))).toList()
            agentJob.join()

            assertEquals(
                listOf(
                    AcpEvent.ThoughtChunk("thinking..."),
                    AcpEvent.Plan(listOf("Step 1", "Step 2")),
                    AcpEvent.Finished("end_turn"),
                ),
                events,
            )
        }
    }

    @Test fun unknownServerRequestGetsMethodNotFound() = runTest {
        val transport = FakeTransport()
        withClient(transport) {
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":99,"method":"fs/read_text_file","params":{"path":"/etc/passwd"}}""",
            )
            val reply = transport.nextSentJson()
            assertEquals(99, reply["id"]!!.jsonPrimitive.int)
            assertEquals(-32601, reply["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
        }
    }

    @Test fun permissionRequestWithNoActiveTurnAutoCancelled() = runTest {
        val transport = FakeTransport()
        withClient(transport) {
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":42,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"run_command","args":{"command":"ls"}},"options":[{"optionId":"allow","name":"Allow","kind":"allow_once"}]}}""",
            )
            val reply = transport.nextSentJson()
            assertEquals(42, reply["id"]!!.jsonPrimitive.int)
            assertEquals(
                "cancelled",
                reply["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content,
            )
        }
    }

    @Test fun newSessionSkipsSetConfigWhenAlreadyLow() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val newReq = transport.nextSentJson()
                assertEquals("session/new", newReq["method"]!!.jsonPrimitive.content)
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${newReq["id"]},"result":{"sessionId":"s2","configOptions":[{"id":"thought_level","currentValue":"low"}]}}""",
                )
                val promptReq = transport.nextSentJson()
                assertEquals("session/prompt", promptReq["method"]!!.jsonPrimitive.content)
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""")
            }

            assertEquals("s2", client.newSession("/sdcard", emptyList()))
            val events = client.prompt("s2", listOf(ContentBlock.Text("hi"))).toList()
            agentJob.join()
            assertEquals(listOf(AcpEvent.Finished("end_turn")), events)
        }
    }

    @Test fun promptSerializesMultiModalBlocksAndHandlesRpcError() = runTest {
        val transport = FakeTransport()
        val warnings = mutableListOf<String>()
        withClient(transport, warn = { warnings += it }) { client ->
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                val promptBlocks = promptReq["params"]!!.jsonObject["prompt"]!!.jsonArray
                assertEquals(4, promptBlocks.size)
                assertEquals("text", promptBlocks[0].jsonObject["type"]!!.jsonPrimitive.content)
                assertEquals("image", promptBlocks[1].jsonObject["type"]!!.jsonPrimitive.content)
                assertEquals("YWJj", promptBlocks[1].jsonObject["data"]!!.jsonPrimitive.content)
                assertEquals("resource_link", promptBlocks[2].jsonObject["type"]!!.jsonPrimitive.content)
                assertEquals("resource", promptBlocks[3].jsonObject["type"]!!.jsonPrimitive.content)
                assertEquals(
                    "file:///sdcard/a.txt",
                    promptBlocks[3].jsonObject["resource"]!!.jsonObject["uri"]!!.jsonPrimitive.content,
                )

                transport.incomingChannel.send("\u0000\u0001\u0002binary-garbage")
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${promptReq["id"]},"error":{"code":-32000,"message":"quota exceeded"}}""",
                )
            }

            val events = client.prompt(
                "s1",
                listOf(
                    ContentBlock.Text("describe"),
                    ContentBlock.Image("image/png", "YWJj"),
                    ContentBlock.ResourceLink("file:///sdcard/b.pdf", "b.pdf", "application/pdf", 42L),
                    ContentBlock.Resource("file:///sdcard/a.txt", "text/plain", "note"),
                ),
            ).toList()
            agentJob.join()

            assertEquals(1, warnings.size)
            assertEquals(listOf(AcpEvent.Error("quota exceeded")), events)
        }
    }

    @Test fun suspendedSendDoesNotBlockReadLoopAndWritesAreSerialized() = runTest {
        val sendStarted = CompletableDeferred<Unit>()
        val sendGate = CompletableDeferred<Unit>()
        var blockOnSend = false
        val transport = FakeTransport(
            onSend = {
                if (blockOnSend) {
                    sendStarted.complete(Unit)
                    sendGate.await()
                }
            },
        )
        withClient(transport) { client ->
            val initDeferred = async { client.initialize() }
            val initReq = transport.nextSentJson()

            blockOnSend = true
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":99,"method":"fs/read_text_file","params":{"path":"/etc/passwd"}}""",
            )
            withTimeout(1_000) { sendStarted.await() }

            // Even while transport.send() is suspended on the -32601 reply, readLoop must process incoming lines.
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":${initReq["id"]},"result":{"protocolVersion":1,"agentInfo":{"name":"Antigravity","version":"1.0"}}}""",
            )
            val info = withTimeout(1_000) { initDeferred.await() }
            assertEquals("Antigravity", info.name)

            // Queue concurrent writes while the first send is still suspended.
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":100,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"name":"ls"},"options":[]}}""",
            )
            val cancelJob = launch { client.cancel("s1") }
            val permJob = launch { client.respondPermission(JsonPrimitive(101), "allow_once") }
            runCurrent()

            sendGate.complete(Unit)
            cancelJob.join()
            permJob.join()

            val sentIdsOrMethods = List(4) { transport.nextSentJson() }
            assertEquals(-32601, sentIdsOrMethods[0]["error"]!!.jsonObject["code"]!!.jsonPrimitive.int)
            assertEquals(1, transport.maxConcurrentSends.get())
        }
    }

    @Test fun promptCollectorCancelledMidTurnClearsActiveTurn() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val promptReqDeferred = CompletableDeferred<JsonObject>()
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                promptReqDeferred.complete(promptReq)
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"first"}}}}""",
                )
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"second"}}}}""",
                )
            }

            val events = client.prompt("s1", listOf(ContentBlock.Text("hi"))).take(1).toList()
            assertEquals(listOf(AcpEvent.MessageChunk(ContentBlock.Text("first"))), events)
            agentJob.join()

            // Later permission request for the same session must be answered cancelled because activeTurn was cleared.
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","id":55,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"toolCallId":"tc1","title":"Run","kind":"execute","status":"pending"},"options":[{"optionId":"allow_once","name":"Allow","kind":"allow_once"}]}}""",
            )
            val permReply = transport.nextSentJson()
            assertEquals(55, permReply["id"]!!.jsonPrimitive.int)
            assertEquals(
                "cancelled",
                permReply["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content,
            )

            // Late prompt response is ignored cleanly.
            val promptId = promptReqDeferred.await()["id"]!!
            transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$promptId,"result":{"stopReason":"end_turn"}}""")
            client.cancel("s1")
            assertEquals("session/cancel", transport.nextSentJson()["method"]!!.jsonPrimitive.content)
        }
    }

    @Test fun sessionUpdateWithNoActivePromptIgnored() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            transport.incomingChannel.send(
                """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"orphan"}}}}""",
            )
            runCurrent()
            val agentJob = launch {
                val promptReq = transport.nextSentJson()
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${promptReq["id"]},"result":{"stopReason":"end_turn"}}""",
                )
            }
            val events = client.prompt("s1", listOf(ContentBlock.Text("hi"))).toList()
            agentJob.join()
            assertEquals(listOf(AcpEvent.Finished("end_turn")), events)
        }
    }

    @Test fun rpcThrowsAcpExceptionOnJsonRpcError() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val agentJob = launch {
                val initReq = transport.nextSentJson()
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${initReq["id"]},"error":{"code":-32602,"message":"bad params"}}""",
                )
            }

            val caught = try {
                client.initialize()
                null
            } catch (e: AcpException) {
                e
            }
            agentJob.join()
            assertNotNull(caught)
            assertEquals(-32602, caught!!.code)
            assertEquals("bad params", caught.message)
        }
    }

    @Test fun inFlightRpcThrowsIOExceptionOnClose() = runTest {
        val transport = FakeTransport()
        withClient(transport) { client ->
            val deferred = async {
                try {
                    client.initialize()
                    null
                } catch (e: IOException) {
                    e
                }
            }
            transport.nextSentJson()
            client.close()
            val caught = deferred.await()
            assertNotNull(caught)
            assertFalse(caught is AcpException)
        }
    }

    @Test fun newSessionIgnoresRejectedSetConfigOption() = runTest {
        val transport = FakeTransport()
        val warnings = mutableListOf<String>()
        withClient(transport, warn = { warnings += it }) { client ->
            val agentJob = launch {
                val newReq = transport.nextSentJson()
                assertEquals("session/new", newReq["method"]!!.jsonPrimitive.content)
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${newReq["id"]},"result":{"sessionId":"s3","configOptions":[{"id":"thought_level","currentValue":"high"}]}}""",
                )
                val cfgReq = transport.nextSentJson()
                assertEquals("session/set_config_option", cfgReq["method"]!!.jsonPrimitive.content)
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":${cfgReq["id"]},"error":{"code":-32602,"message":"unsupported config"}}""",
                )
            }

            val sessionId = client.newSession("/sdcard", emptyList())
            agentJob.join()
            assertEquals("s3", sessionId)
            assertEquals(1, warnings.size)
            assertTrue(warnings.single().contains("set_config_option"))
        }
    }

    @Test fun redactAcpLogScrubsAuthorizationBearerAndTokenFields() = runTest {
        val direct = redactAcpLog(
            """{"headers":[{"name":"Authorization","value":"Basic dXNlcjpwYXNz"}],"Authorization":"Bearer top-secret-1","token":"tok-123","access_token":"acc-456","authToken":"auth-789","max_tokens":100,"nested":"{\"Authorization\":\"Bearer nested-secret\",\"token\":\"nested-tok\"}","cmd":"curl -H 'Authorization: Bearer header-secret' https://example.com"}""",
        )
        for (secret in listOf("dXNlcjpwYXNz", "top-secret-1", "tok-123", "acc-456", "auth-789", "nested-secret", "nested-tok", "header-secret")) {
            assertFalse("Secret '$secret' leaked in: $direct", direct.contains(secret))
        }
        assertTrue(direct.contains("[REDACTED]"))
        assertTrue(direct.contains(""""max_tokens":100"""))

        val transport = FakeTransport()
        val logs = mutableListOf<String>()
        val client = AcpClient(transport, backgroundScope, debugLog = { logs += it })
        try {
            val job = launch {
                val promptReq = transport.nextSentJson()
                val id = promptReq["id"]!!
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","id":77,"method":"session/request_permission","params":{"sessionId":"s1","toolCall":{"toolCallId":"tc1","title":"Fetch","rawInput":{"headers":{"Authorization":"Bearer perm-secret"},"token":"perm-tok"}},"options":[{"optionId":"reject_once","name":"Deny","kind":"reject_once"}]}}""",
                )
                transport.nextSentJson() // perm reply
                transport.incomingChannel.send(
                    """{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s1","update":{"sessionUpdate":"tool_call","toolCallId":"tc2","title":"Call","rawInput":{"Authorization":"Bearer update-secret","relayToken":"relay-tok"}}}}""",
                )
                transport.incomingChannel.send("""{"jsonrpc":"2.0","id":$id,"result":{"stopReason":"end_turn"}}""")
            }

            client.prompt("s1", listOf(ContentBlock.Text("go"))).collect { ev ->
                if (ev is AcpEvent.PermissionRequest) client.respondPermission(ev.requestId, "reject_once")
            }
            job.join()

            assertEquals(2, logs.size)
            val joined = logs.joinToString("\n")
            for (secret in listOf("perm-secret", "perm-tok", "update-secret", "relay-tok")) {
                assertFalse("Secret '$secret' leaked in ACP debugLog: $joined", joined.contains(secret))
            }
            assertTrue(joined.contains("[REDACTED]"))
        } finally {
            client.close()
        }
    }
}
