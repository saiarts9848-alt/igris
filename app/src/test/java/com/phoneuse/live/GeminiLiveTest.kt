package com.phoneuse.live

import com.phoneuse.i18n.Lang
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class GeminiLiveTest {
    private var wasKorean = false

    @Before fun setUp() {
        wasKorean = Lang.korean
        Lang.korean = false
    }

    @After fun tearDown() {
        Lang.korean = wasKorean
    }

    @Test fun guideDeclaresOnlyPoint() {
        val setup = Json.parseToJsonElement(LiveProtocol.setup(false)).jsonObject.getValue("setup").jsonObject
        val tools = setup.getValue("tools").jsonArray.single().jsonObject.getValue("functionDeclarations").jsonArray
        assertEquals("point", tools.single().jsonObject.getValue("name").jsonPrimitive.content)
        assertEquals("BLOCKING", tools.single().jsonObject.getValue("behavior").jsonPrimitive.content)
    }

    @Test fun setupIncludesFolaVoiceTranscriptionCompressionResumptionAndAsyncTools() {
        val setup = Json.parseToJsonElement(
            LiveProtocol.setup(control = true, model = "gemini-4-live", resumptionHandle = "handle-abc"),
        ).jsonObject.getValue("setup").jsonObject
        assertEquals("models/gemini-4-live", setup.getValue("model").jsonPrimitive.content)
        val gen = setup.getValue("generationConfig").jsonObject
        assertEquals(listOf("AUDIO"), gen.getValue("responseModalities").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            "Fola",
            gen.getValue("speechConfig").jsonObject
                .getValue("voiceConfig").jsonObject
                .getValue("prebuiltVoiceConfig").jsonObject
                .getValue("voiceName").jsonPrimitive.content,
        )
        assertTrue("outputAudioTranscription" in setup)
        assertTrue("slidingWindow" in setup.getValue("contextWindowCompression").jsonObject)
        assertEquals("handle-abc", setup.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)

        val decls = setup.getValue("tools").jsonArray.single().jsonObject
            .getValue("functionDeclarations").jsonArray
            .associateBy { it.jsonObject.getValue("name").jsonPrimitive.content }
        assertEquals(setOf("point", "tap", "type", "scroll", "swipe", "back", "home", "open_app", "run_task"), decls.keys)
        assertEquals("BLOCKING", decls.getValue("point").jsonObject.getValue("behavior").jsonPrimitive.content)
        for (asyncTool in listOf("tap", "type", "scroll", "swipe", "back", "home", "open_app", "run_task")) {
            assertEquals("NON_BLOCKING", decls.getValue(asyncTool).jsonObject.getValue("behavior").jsonPrimitive.content)
        }
        val typeParams = decls.getValue("type").jsonObject.getValue("parameters").jsonObject
        assertEquals("BOOLEAN", typeParams.getValue("properties").jsonObject.getValue("submit").jsonObject.getValue("type").jsonPrimitive.content)
        assertFalse("submit" in typeParams.getValue("required").jsonArray.map { it.jsonPrimitive.content })

        val scrollParams = decls.getValue("scroll").jsonObject.getValue("parameters").jsonObject
        assertEquals(listOf("direction"), scrollParams.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(
            listOf("up", "down", "left", "right"),
            scrollParams.getValue("properties").jsonObject.getValue("direction").jsonObject.getValue("enum").jsonArray.map { it.jsonPrimitive.content },
        )
    }

    @Test fun socketHandshakeStreamsCancellationAndReplay() = runBlocking {
        val server = MockWebServer()
        val messages = Channel<String>(10)
        val connected = CompletableDeferred<WebSocket>()
        val events = Channel<String>(10)
        val peer = object : LivePeer {
            override suspend fun stream(send: (String) -> Unit) {
                send(LiveProtocol.media(byteArrayOf(0, 1), false))
                send(LiveProtocol.media(byteArrayOf(2, 3), true))
                send(LiveProtocol.AUDIO_END)
                send(LiveProtocol.text("안녕"))
                awaitCancellation()
            }
            override fun play(pcm: ByteArray) { events.trySend(pcm.joinToString()) }
            override fun interrupt() { events.trySend("interrupt") }
            override suspend fun perform(call: LiveCall): String {
                events.send(call.id)
                if (call.id == "1") try { awaitCancellation() } finally { events.trySend("cancelled") }
                return "ok"
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { connected.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) { messages.trySend(text) }
        }))
        val endpoint = server.url("/live").toString()
        val job = launch { connectLive(OkHttpClient(), "mock-key", true, peer, endpoint) }
        try {
            withTimeout(8000) {
                val ws = connected.await()
                assertTrue(messages.receive().contains("models/gemini-live-1"))
                val req = server.takeRequest()
                assertEquals("mock-key", req.getHeader("x-goog-api-key"))
                assertFalse(req.path!!.contains("mock-key"))
                assertTrue(messages.tryReceive().isFailure)
                ws.send("""{"setupComplete":{}}""".encodeUtf8())
                assertTrue(messages.receive().contains("audio/pcm;rate=16000"))
                assertTrue(messages.receive().contains("image/jpeg"))
                assertTrue(messages.receive().contains("audioStreamEnd"))
                assertEquals("""{"realtimeInput":{"text":"안녕"}}""", messages.receive())
                ws.send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AAE="}}]}}}""")
                assertEquals("0, 1", events.receive())
                fun call(id: String) = ws.send("""{"toolCall":{"functionCalls":[{"id":"$id","name":"back"}]}}""")
                call("1")
                assertEquals("1", events.receive())
                ws.send("""{"toolCallCancellation":{"ids":["1"]}}""")
                assertEquals("cancelled", events.receive())
                assertEquals("interrupt", events.receive())
                call("1")
                call("2")
                assertEquals("2", events.receive())
                val result = messages.receive()
                assertTrue(result.contains("\"id\":\"2\"") && result.contains("\"result\":\"ok\""))
                ws.send("""{"serverContent":{"interrupted":true}}""")
                assertEquals("interrupt", events.receive())
            }
        } finally {
            job.cancelAndJoin()
            server.shutdown()
        }
    }

    @Test fun goAwayTriggersCleanReconnectWithResumptionHandleAndTranscriptCallbacks(): Unit = runBlocking {
        val server = MockWebServer()
        val setups = Channel<JsonObject>(4)
        val ws1 = CompletableDeferred<WebSocket>()
        val ws2 = CompletableDeferred<WebSocket>()
        val transcripts = Channel<Pair<String, String>>(10)
        val handles = Channel<String>(4)
        val boundaries = Channel<Triple<Boolean, Boolean, Boolean>>(4)

        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { ws1.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = Json.parseToJsonElement(text).jsonObject
                if ("setup" in obj) setups.trySend(obj)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { ws2.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = Json.parseToJsonElement(text).jsonObject
                if ("setup" in obj) setups.trySend(obj)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }))

        val peer = object : LivePeer {
            override suspend fun stream(send: (String) -> Unit) { awaitCancellation() }
            override fun play(pcm: ByteArray) = Unit
            override fun interrupt() = Unit
            override suspend fun perform(call: LiveCall) = "ok"
            override fun onTranscript(source: String, text: String) { transcripts.trySend(source to text) }
            override fun onResumptionHandle(handle: String) { handles.trySend(handle) }
            override fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) {
                boundaries.trySend(Triple(interrupted, turnComplete, generationComplete))
            }
        }

        val job = launch {
            connectLive(OkHttpClient(), "key-1", true, peer, server.url("/live").toString(), model = "gemini-4-live")
        }
        var s1: WebSocket? = null
        var s2: WebSocket? = null
        try {
            withTimeout(8000) {
                val firstWs = ws1.await().also { s1 = it }
                val setup1 = setups.receive().getValue("setup").jsonObject
                assertEquals("models/gemini-4-live", setup1.getValue("model").jsonPrimitive.content)
                assertFalse("handle" in setup1.getValue("sessionResumption").jsonObject)
                firstWs.send("""{"setupComplete":{}}""")
                firstWs.send("""{"sessionResumptionUpdate":{"newHandle":"resume-token-9","resumable":true}}""")
                assertEquals("resume-token-9", handles.receive())
                firstWs.send("""{"serverContent":{"outputTranscription":{"text":"Opening "}}}""")
                assertEquals("output" to "Opening ", transcripts.receive())
                firstWs.send("""{"goAway":{"timeLeft":"10s"}}""")

                val secondWs = ws2.await().also { s2 = it }
                val setup2 = setups.receive().getValue("setup").jsonObject
                assertEquals("resume-token-9", setup2.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)
                secondWs.send("""{"setupComplete":{}}""")
                secondWs.send("""{"serverContent":{"outputTranscription":{"text":"now."},"turnComplete":true}}""")
                assertEquals("output" to "now.", transcripts.receive())
                assertEquals(Triple(false, true, false), boundaries.receive())
                firstWs.close(1000, null)
                secondWs.close(1000, null)
            }
        } finally {
            job.cancelAndJoin()
            try { s1?.close(1000, null) } catch (_: Exception) {}
            try { s2?.close(1000, null) } catch (_: Exception) {}
            server.shutdown()
        }
    }

    @Test fun asyncToolDoesNotBlockSocketReadsOrStreaming() = runBlocking {
        val server = MockWebServer()
        val messages = Channel<String>(20)
        val wsRef = CompletableDeferred<WebSocket>()
        val toolGate = CompletableDeferred<Unit>()
        val audioReceived = Channel<ByteArray>(4)

        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { wsRef.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) { messages.trySend(text) }
        }))

        val peer = object : LivePeer {
            override suspend fun stream(send: (String) -> Unit) {
                while (currentCoroutineContext().isActive) {
                    send(LiveProtocol.media(byteArrayOf(7, 8), true))
                    delay(50)
                }
            }
            override fun play(pcm: ByteArray) { audioReceived.trySend(pcm) }
            override fun interrupt() = Unit
            override suspend fun perform(call: LiveCall): String {
                toolGate.await()
                return "done"
            }
        }

        val job = launch { connectLive(OkHttpClient(), "key-1", true, peer, server.url("/live").toString()) }
        try {
            withTimeout(8000) {
                val ws = wsRef.await()
                messages.receive() // setup
                ws.send("""{"setupComplete":{}}""")
                ws.send("""{"toolCall":{"functionCalls":[{"id":"c1","name":"tap","args":{"x":500,"y":500,"risk":"none"}}]}}""")
                // While tool c1 is still suspended on toolGate, incoming audio and outgoing video still flow.
                ws.send("""{"serverContent":{"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQID"}}]}}}""")
                assertEquals(listOf<Byte>(1, 2, 3), audioReceived.receive().toList())
                assertTrue(messages.receive().contains("image/jpeg"))
                toolGate.complete(Unit)
                var reply: String
                do {
                    reply = messages.receive()
                } while (!reply.contains("toolResponse"))
                assertTrue(reply.contains("\"id\":\"c1\"") && reply.contains("\"result\":\"done\""))
            }
        } finally {
            job.cancelAndJoin()
            server.shutdown()
        }
    }
}
