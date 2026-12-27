package com.phoneuse.voice

import com.phoneuse.app.VoiceLanguage
import com.phoneuse.ui.voice.groqLanguageTag
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class GroqWhisperTranscriberTest {
    private lateinit var server: MockWebServer
    private val http = OkHttpClient()

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun buildsValid16kHzMonoWavHeader() {
        val pcm = ByteArray(640) { (it % 127).toByte() }
        val wav = GroqWhisperTranscriber.buildWav(pcm, sampleRate = 16_000)
        assertEquals(44 + pcm.size, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))

        val buf = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + pcm.size, buf.getInt(4))
        assertEquals(16, buf.getInt(16)) // PCM chunk size
        assertEquals(1.toShort(), buf.getShort(20)) // PCM format
        assertEquals(1.toShort(), buf.getShort(22)) // Mono
        assertEquals(16_000, buf.getInt(24)) // Sample rate
        assertEquals(32_000, buf.getInt(28)) // Byte rate
        assertEquals(2.toShort(), buf.getShort(32)) // Block align
        assertEquals(16.toShort(), buf.getShort(34)) // Bits per sample
        assertEquals(pcm.size, buf.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }

    @Test
    fun parsesTranscriptAndHandlesEmptyOrMalformedJson() {
        assertEquals("Open YouTube", GroqWhisperTranscriber.parseTranscript("""{"text":"  Open   YouTube  "}"""))
        assertEquals("", GroqWhisperTranscriber.parseTranscript("""{"text":"   "}"""))
        assertEquals("", GroqWhisperTranscriber.parseTranscript("""{"text":null}"""))
        assertEquals("", GroqWhisperTranscriber.parseTranscript("""{}"""))
        assertEquals("", GroqWhisperTranscriber.parseTranscript("not-json"))
    }

    @Test
    fun sendsMultipartPostWithBearerAuthAndKoreanLanguageWithoutKeyInUrl() = runBlocking {
        val key = "gsk_test_secret_12345"
        server.enqueue(MockResponse().setBody("""{"text":"  유튜브   열어줘  "}"""))
        val wav = GroqWhisperTranscriber.buildWav(ByteArray(320) { 1 })

        val text = GroqWhisperTranscriber.transcribe(
            http = http,
            apiKey = "  $key  ",
            wavBytes = wav,
            languageTag = "ko",
            endpointUrl = server.url("/openai/v1/audio/transcriptions").toString(),
        )
        assertEquals("유튜브 열어줘", text)

        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("Bearer $key", req.getHeader("Authorization"))
        assertFalse(req.requestUrl.toString().contains(key))
        assertTrue(req.getHeader("Content-Type").orEmpty().startsWith("multipart/form-data"))

        val body = req.body.readUtf8()
        assertTrue(body.contains("""name="model""""))
        assertTrue(body.contains(GroqWhisperTranscriber.MODEL))
        assertTrue(body.contains("""name="file"; filename="audio.wav""""))
        assertTrue(body.contains("Content-Type: audio/wav"))
        assertTrue(body.contains("""name="response_format""""))
        assertTrue(body.contains("json"))
        assertTrue(body.contains("""name="language""""))
        assertTrue(body.contains("\r\nko\r\n") || body.contains("\nko\n"))
    }

    @Test
    fun handlesEnglishAndNullOrUnsupportedLanguageParams() = runBlocking {
        val wav = GroqWhisperTranscriber.buildWav(ByteArray(320))
        val endpoint = server.url("/openai/v1/audio/transcriptions").toString()
        server.enqueue(MockResponse().setBody("""{"text":"Turn on Wi-Fi"}"""))
        server.enqueue(MockResponse().setBody("""{"text":"Auto detected"}"""))
        server.enqueue(MockResponse().setBody("""{"text":"Ignored tag"}"""))

        assertEquals("Turn on Wi-Fi", GroqWhisperTranscriber.transcribe(http, "gsk_en", wav, "en", endpoint))
        assertEquals("Auto detected", GroqWhisperTranscriber.transcribe(http, "gsk_sys", wav, null, endpoint))
        assertEquals("Ignored tag", GroqWhisperTranscriber.transcribe(http, "gsk_other", wav, "fr", endpoint))

        val enBody = server.takeRequest().body.readUtf8()
        assertTrue(enBody.contains("""name="language""""))
        assertTrue(enBody.contains("\r\nen\r\n") || enBody.contains("\nen\n"))

        val nullBody = server.takeRequest().body.readUtf8()
        assertFalse(nullBody.contains("""name="language""""))

        val otherBody = server.takeRequest().body.readUtf8()
        assertFalse(otherBody.contains("""name="language""""))
    }

    @Test
    fun returnsNullOnErrorsBlankResponsesOrMissingInput() = runBlocking {
        val wav = GroqWhisperTranscriber.buildWav(ByteArray(320))
        val endpoint = server.url("/openai/v1/audio/transcriptions").toString()

        assertNull(GroqWhisperTranscriber.transcribe(http, "   ", wav, "ko", endpoint))
        assertNull(GroqWhisperTranscriber.transcribe(http, "gsk_ok", ByteArray(0), "ko", endpoint))
        assertEquals(0, server.requestCount)

        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":{"message":"invalid key"}}"""))
        assertNull(GroqWhisperTranscriber.transcribe(http, "gsk_bad", wav, "ko", endpoint))

        server.enqueue(MockResponse().setResponseCode(500).setBody("server error"))
        assertNull(GroqWhisperTranscriber.transcribe(http, "gsk_500", wav, "en", endpoint))

        server.enqueue(MockResponse().setBody("""{"text":"   "}"""))
        assertNull(GroqWhisperTranscriber.transcribe(http, "gsk_blank", wav, null, endpoint))
    }

    @Test
    fun mapsVoiceLanguageDirectlyForGroq() {
        assertEquals("ko", groqLanguageTag(VoiceLanguage.KOREAN))
        assertEquals("en", groqLanguageTag(VoiceLanguage.ENGLISH))
        assertNull(groqLanguageTag(VoiceLanguage.SYSTEM))
    }
}
