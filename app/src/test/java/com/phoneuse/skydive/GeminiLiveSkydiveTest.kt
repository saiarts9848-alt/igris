package com.phoneuse.skydive

import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.FakeDeviceController
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.i18n.Lang
import com.phoneuse.live.LiveAudio
import com.phoneuse.live.LiveProtocol
import com.phoneuse.risk.RiskCategory
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class GeminiLiveSkydiveTest {
    private var wasKorean = false

    @Before fun setUp() {
        wasKorean = Lang.korean
        Lang.korean = false
    }

    @After fun tearDown() {
        Lang.korean = wasKorean
    }

    @Test fun liveAudioDualBargeInAndTrailingAudioDrop() {
        val audio = LiveAudio()
        var bargeIns = 0
        audio.enqueue(byteArrayOf(1, 2, 3, 4))
        audio.activelyPlaying = true

        // Loud 16 kHz PCM16 LE frame (~5000 amplitude > BARGE_IN_RMS_THRESHOLD).
        val loud = ByteArray(LiveAudio.CHUNK_BYTES).apply {
            for (i in indices step 2) {
                val sample = 5000
                this[i] = (sample and 0xFF).toByte()
                this[i + 1] = (sample shr 8).toByte()
            }
        }
        val l1 = audio.processMicFrame(loud) { bargeIns++ }
        assertTrue(l1 > 0f)
        assertEquals(0, bargeIns)
        assertFalse(audio.bargeInMuted)

        // Second consecutive loud frame triggers client barge-in.
        audio.processMicFrame(loud) { bargeIns++ }
        assertEquals(1, bargeIns)
        assertTrue(audio.bargeInMuted)
        assertFalse(audio.activelyPlaying)

        // Trailing modelTurn chunks are dropped while bargeInMuted == true.
        audio.enqueue(byteArrayOf(9, 9))
        assertTrue(audio.bargeInMuted)

        // Server turnComplete / interrupted clears bargeInMuted.
        audio.onServerTurnBoundary(interrupted = false, turnComplete = true, generationComplete = false)
        assertFalse(audio.bargeInMuted)
    }

    @Test fun fourStreamSessionExecutesToolsShowsTapVisualTranscribedRepliesAndReplaysGoAway(): Unit = runBlocking {
        val server = MockWebServer()
        val setups = Channel<JsonObject>(4)
        val outgoing = Channel<JsonObject>(32)
        val ws1 = CompletableDeferred<WebSocket>()
        val ws2 = CompletableDeferred<WebSocket>()

        fun listener(target: CompletableDeferred<WebSocket>) = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { target.complete(webSocket) }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = Json.parseToJsonElement(text).jsonObject
                if ("setup" in obj) setups.trySend(obj) else outgoing.trySend(obj)
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
        }

        server.enqueue(MockResponse().withWebSocketUpgrade(listener(ws1)))
        server.enqueue(MockResponse().withWebSocketUpgrade(listener(ws2)))

        val button = UiNode(1, listOf(1), "Button", "Wi-Fi", null, null, null, Bounds(400, 900, 600, 1100), clickable = true)
        val device = FakeDeviceController(listOf(ScreenSnapshot("com.android.settings", 1000, 2000, listOf(button)))).apply {
            apps = listOf(AppInfo("com.android.settings", "Settings"))
        }
        val gate = FakeUserGate().apply { confirmResult = false }
        val host = FakeSkydiveHost()
        val audio = FakeAudioPort()
        val bg = MutableStateFlow<Long?>(1000L)
        var clockMs = 1000L

        val session = GeminiLiveSkydiveSession(
            http = OkHttpClient(),
            keys = listOf("AIza-test-key"),
            model = "gemini-4-live",
            controller = device,
            host = host,
            riskGate = gate,
            backgroundSince = bg,
            hasMicrophone = true,
            talk = true,
            audio = audio,
            endpoint = server.url("/live").toString(),
            frameIntervalMs = 50L,
            syntheticGraceMs = 1200L,
            nowMs = { clockMs },
        )

        val runDeferred = async { session.run("Open Settings") }
        var s1Ref: WebSocket? = null
        var s2Ref: WebSocket? = null
        try {
            withTimeout(8000) {
                val s1 = ws1.await().also { s1Ref = it }
                val setup1 = setups.receive().getValue("setup").jsonObject
                assertEquals("models/gemini-4-live", setup1.getValue("model").jsonPrimitive.content)
                s1.send("""{"setupComplete":{}}""")

                // Wait for video frame & mic audio & initial text goal.
                var sawText = false
                var sawVideo = false
                var sawAudio = false
                while (!sawText || !sawVideo || !sawAudio) {
                    val msg = outgoing.receive()
                    val rt = msg["realtimeInput"]?.jsonObject ?: continue
                    if (rt["text"]?.jsonPrimitive?.content == "Open Settings") sawText = true
                    if ("video" in rt) sawVideo = true
                    if ("audio" in rt) sawAudio = true
                }

                // Server outputs spoken audio + transcription.
                s1.send("""{"serverContent":{"outputTranscription":{"text":"Opening Settings "}}}""")
                s1.send("""{"serverContent":{"outputTranscription":{"text":"now."},"modelTurn":{"parts":[{"inlineData":{"mimeType":"audio/pcm;rate=24000","data":"AQID"}}]},"turnComplete":true}}""")
                assertEquals(listOf<Byte>(1, 2, 3), audio.played.receive().toList())
                var latestReply: Pair<String, Boolean>
                do {
                    latestReply = host.replies.receive()
                } while (!latestReply.first.contains("Opening Settings now."))
                assertTrue(latestReply.first.contains("Opening Settings now."))

                // Server outputs audio/transcription test already collected "Opening Settings now.".
                // Tool: open_app -> fresh frame -> tap(none) -> fresh frame -> tap(money, declined).
                s1.send("""{"toolCall":{"functionCalls":[{"id":"t1","name":"open_app","args":{"name":"Settings"}}]}}""")
                val r1 = awaitToolResponse(outgoing, "t1")
                assertTrue(r1, r1.contains("Dispatched"))
                assertTrue("launchApp(com.android.settings)" in device.calls)

                awaitVideoFrame(outgoing)
                s1.send("""{"toolCall":{"functionCalls":[{"id":"t2","name":"tap","args":{"x":500,"y":500,"risk":"none"}}]}}""")
                val r2 = awaitToolResponse(outgoing, "t2")
                assertTrue(r2, r2.contains("Dispatched"))
                assertTrue(host.visuals.receive() is InputVisual.Tap)

                awaitVideoFrame(outgoing)
                s1.send("""{"toolCall":{"functionCalls":[{"id":"t3","name":"tap","args":{"x":500,"y":500,"risk":"money"}}]}}""")
                val r3 = awaitToolResponse(outgoing, "t3")
                assertTrue(r3, r3.contains("Blocked"))
                assertEquals(RiskCategory.MONEY, gate.confirms.single().first)

                // Session resumption + goAway triggers clean reconnect.
                s1.send("""{"sessionResumptionUpdate":{"newHandle":"sky-handle-2","resumable":true}}""")
                s1.send("""{"goAway":{"timeLeft":"5s"}}""")

                val s2 = ws2.await().also { s2Ref = it }
                val setup2 = setups.receive().getValue("setup").jsonObject
                assertEquals("sky-handle-2", setup2.getValue("sessionResumption").jsonObject.getValue("handle").jsonPrimitive.content)
                s2.send("""{"setupComplete":{}}""")

                // Synthetic touch inside grace window does NOT pause; outside grace window DOES pause.
                clockMs = 1500L
                session.onUserTouchOutside()
                assertFalse(session.isPaused)

                clockMs = 5000L
                session.onUserTouchOutside()
                assertTrue(session.isPaused)
                assertTrue(host.notices.receive().contains("Paused"))

                // Tool call while paused is rejected without touching the phone.
                s2.send("""{"toolCall":{"functionCalls":[{"id":"t4","name":"back"}]}}""")
                val r4 = awaitToolResponse(outgoing, "t4")
                assertTrue(r4.contains("Paused"))

                session.stop()
                val result = runDeferred.await()
                assertEquals(SessionOutcome.COMPLETED, result.outcome)
                assertEquals(2, result.effects)
                assertEquals(listOf("Opening Settings now."), result.replies)
                s1.close(1000, null)
                s2.close(1000, null)
            }
        } finally {
            session.stop()
            try { s1Ref?.close(1000, null) } catch (_: Exception) {}
            try { s2Ref?.close(1000, null) } catch (_: Exception) {}
            server.shutdown()
        }
    }

    private suspend fun awaitVideoFrame(outgoing: Channel<JsonObject>) {
        while (true) {
            val msg = outgoing.receive()
            val rt = msg["realtimeInput"]?.jsonObject ?: continue
            if ("video" in rt) return
        }
    }

    private suspend fun awaitToolResponse(outgoing: Channel<JsonObject>, id: String): String {
        while (true) {
            val msg = outgoing.receive()
            val resp = msg["toolResponse"]?.jsonObject?.get("functionResponses")?.jsonArray
                ?.firstOrNull()?.jsonObject ?: continue
            if (resp["id"]?.jsonPrimitive?.content == id) {
                return resp.getValue("response").jsonObject.getValue("result").jsonPrimitive.content
            }
        }
    }

    private class FakeSkydiveHost : SkydiveHost {
        val visuals = Channel<InputVisual>(16)
        val replies = Channel<Pair<String, Boolean>>(16)
        val notices = Channel<String>(16)
        val statuses = Channel<String>(32)

        override fun isScreenAvailable() = true
        override suspend fun isBubbleCovered(x: Int, y: Int) = false
        override suspend fun stepBubbleAside() = Unit
        override suspend fun <T> passThroughBubble(block: suspend () -> T): T = block()
        override fun showTapVisual(visual: InputVisual) { visuals.trySend(visual) }
        override fun closeVisual() = Unit
        override fun setStatus(line: String, busy: Boolean) { statuses.trySend(line) }
        override fun showReply(text: String, update: Boolean) { replies.trySend(text to update) }
        override fun showNotice(text: String) { notices.trySend(text) }
        override fun setVoice(on: Boolean) = Unit
        override fun isTyping() = false
    }

    private class FakeAudioPort : LiveAudioPort {
        val played = Channel<ByteArray>(16)
        var interrupts = 0

        override fun enqueue(pcm: ByteArray) { played.trySend(pcm) }
        override fun interrupt() { interrupts++ }
        override fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) = Unit
        override suspend fun record(onLevel: (Float) -> Unit, onSpeechBargeIn: () -> Unit, send: (ByteArray) -> Unit) {
            onLevel(0.25f)
            send(ByteArray(LiveAudio.CHUNK_BYTES))
            awaitCancellation()
        }
        override suspend fun playback() { awaitCancellation() }
    }
}
