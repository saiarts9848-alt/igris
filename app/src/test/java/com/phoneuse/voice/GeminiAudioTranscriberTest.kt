package com.phoneuse.voice

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GeminiAudioTranscriberTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { server.shutdown() }

    @Test fun buildsValid16kHzMonoWavHeader() {
        val pcm = ByteArray(640) { (it % 127).toByte() }
        val wav = GeminiAudioTranscriber.buildWav(pcm, sampleRate = 16_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(1.toShort(), buf.getShort(20)) // PCM
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16_000, buf.getInt(24))
        assertEquals(16.toShort(), buf.getShort(34))
        assertEquals(pcm.size, buf.getInt(40))
    }

    @Test fun parsesTranscriptAndHandlesEmptyResponse() {
        val json = """{"candidates":[{"content":{"parts":[{"text":"  Open   YouTube  "}]}}]}"""
        assertEquals("Open YouTube", GeminiAudioTranscriber.parseTranscript(json))
        assertEquals("", GeminiAudioTranscriber.parseTranscript("""{"candidates":[]}"""))
        assertEquals("", GeminiAudioTranscriber.parseTranscript("not-json"))
    }

    @Test fun rotatesBackupGeminiKeysOn429WithoutPuttingKeyInUrl() = runBlocking {
        val k1 = "AIza-voice-key-1"
        val k2 = "AIza-voice-key-2"
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"RESOURCE_EXHAUSTED"}}"""))
        server.enqueue(
            MockResponse().setBody("""{"candidates":[{"content":{"parts":[{"text":"Turn on Wi-Fi"}]}}]}"""),
        )
        val wav = GeminiAudioTranscriber.buildWav(ByteArray(320))
        val text = GeminiAudioTranscriber.transcribe(
            http = http,
            apiKeys = listOf(k1, k2),
            wavBytes = wav,
            model = "gemini-2.5-flash-lite",
            baseUrl = server.url("/v1beta/models/").toString(),
        )
        assertEquals("Turn on Wi-Fi", text)

        val r1 = server.takeRequest()
        val r2 = server.takeRequest()
        assertEquals(k1, r1.getHeader("x-goog-api-key"))
        assertEquals(k2, r2.getHeader("x-goog-api-key"))
        assertFalse(r1.requestUrl.toString().contains(k1))
        assertFalse(r2.requestUrl.toString().contains(k2))
        assertTrue(r1.path!!.endsWith("/v1beta/models/gemini-2.5-flash-lite:generateContent"))
    }

    @Test fun returnsNullWhenAllKeysExhaustedOrMissing() = runBlocking {
        val wav = GeminiAudioTranscriber.buildWav(ByteArray(320))
        assertNull(GeminiAudioTranscriber.transcribe(http, emptyList(), wav, baseUrl = server.url("/").toString()))
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"quota exceeded"}}"""))
        assertNull(GeminiAudioTranscriber.transcribe(http, listOf("AIza-only"), wav, baseUrl = server.url("/").toString()))
    }
}
