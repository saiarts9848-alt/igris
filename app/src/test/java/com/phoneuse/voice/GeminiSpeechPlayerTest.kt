package com.phoneuse.voice

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GeminiSpeechPlayerTest {
    @Test
    fun buildsInteractionsRequestWithPcm24kAndStream() {
        val body = GeminiSpeechPlayer.buildInteractionsRequestBody("Hello world")
        assertTrue(body.contains("\"model\":\"gemini-3.8-flash-tts\""))
        assertTrue(body.contains("\"mime_type\":\"audio/l16\""))
        assertTrue(body.contains("\"sample_rate\":24000"))
        assertTrue(body.contains("\"stream\":true"))
    }

    @Test
    fun parsesInteractionsSseAudioDelta() {
        val pcm = byteArrayOf(1, 2, 3, 4)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        val json = """{"event_type":"step.delta","delta":{"type":"audio","data":"$b64"}}"""
        assertArrayEquals(pcm, GeminiSpeechPlayer.parseInteractionsSseAudio(json))
        assertNull(GeminiSpeechPlayer.parseInteractionsSseAudio("""{"event_type":"step.delta","delta":{"type":"text","text":"hi"}}"""))
    }

    @Test
    fun parsesGenerateContentAudioInlineData() {
        val pcm = byteArrayOf(9, 8, 7, 6)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        val json = """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/L16","data":"$b64"}}]}}]}"""
        assertArrayEquals(pcm, GeminiSpeechPlayer.parseGenerateContentAudio(json))
    }

    @Test
    fun prepareTextCapsLongAnswersAtSentenceBoundary() {
        val short = GeminiSpeechPlayer.prepareText("  Hello   world.  ")
        assertEquals("Hello world.", short)
        val long = ("This is a sentence. ").repeat(120)
        val prepared = GeminiSpeechPlayer.prepareText(long)
        assertTrue(prepared.length <= 1500)
        assertTrue(prepared.endsWith("."))
    }
}
