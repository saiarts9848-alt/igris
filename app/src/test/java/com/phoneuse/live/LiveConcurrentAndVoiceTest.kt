package com.phoneuse.live

import com.phoneuse.agent.FakeDeviceController
import com.phoneuse.i18n.Lang
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.voice.ClonedVoice
import com.phoneuse.voice.HumanTtsEngine
import com.phoneuse.voice.VoiceCloner
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Base64

class LiveConcurrentAndVoiceTest {
    private var prevKorean = false

    @Before
    fun setUp() {
        prevKorean = Lang.korean
        Lang.korean = false
    }

    @After
    fun tearDown() {
        Lang.korean = prevKorean
    }

    @Test
    fun setupIncludesRunTaskAndCustomVoice() {
        val raw = LiveProtocol.setup(control = true, voiceName = "Kore")
        val root = Json.parseToJsonElement(raw).jsonObject["setup"]!!.jsonObject
        val voice = root["generationConfig"]!!.jsonObject["speechConfig"]!!
            .jsonObject["voiceConfig"]!!.jsonObject["prebuiltVoiceConfig"]!!
            .jsonObject["voiceName"]!!.jsonPrimitive.content
        assertEquals("Kore", voice)

        val decls = root["tools"]!!.jsonArray[0].jsonObject["functionDeclarations"]!!.jsonArray
        assertTrue(decls.any { it.jsonObject["name"]!!.jsonPrimitive.content == "run_task" })
    }

    @Test
    fun liveScreenRunTaskDispatchesToRunner() = runTest {
        var dispatched: String? = null
        val panel = LivePanel(control = true)
        val screen = LiveScreen(
            device = FakeDeviceController(listOf(ScreenSnapshot("demo", 1080, 1920, emptyList()))),
            panel = panel,
            unlocked = { true },
            covered = { false },
            confirmEachStep = false,
            onRunTask = { task ->
                dispatched = task
                true
            },
        )
        val result = screen.perform(
            LiveCall(
                id = "c1",
                name = "run_task",
                args = buildJsonObject { put("task", "open youtube and search lofi") },
            ),
        )
        assertEquals("open youtube and search lofi", dispatched)
        assertTrue(result.startsWith("Task started:"))
    }

    @Test
    fun liveLimitsTunedForFastLowLatency() {
        assertEquals(720, LiveScreen.LIVE_LIMITS.maxEdge)
    }

    @Test
    fun wavWrapAndParseRoundTrip() {
        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val wav = VoiceCloner.wrapPcmAsWav(pcm, sampleRate = 16_000)
        val parsed = HumanTtsEngine.parseWavHeader(wav)
        assertNotNull(parsed)
        assertEquals(16_000, parsed!!.first)
        assertEquals(44, parsed.second)
        assertArrayEquals(pcm, wav.copyOfRange(parsed.second, wav.size))
    }

    @Test
    fun extractGeminiPcmDecodesInlineAudio() {
        val expected = byteArrayOf(10, 20, 30, 40)
        val b64 = Base64.getEncoder().encodeToString(expected)
        val json = """
            {"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"audio/pcm","data":"$b64"}}]}}]}
        """.trimIndent()
        val decoded = HumanTtsEngine.extractGeminiPcm(json)
        assertNotNull(decoded)
        assertArrayEquals(expected, decoded)
    }

    @Test
    fun clonedVoicesJsonRoundTrip() {
        val list = listOf(
            ClonedVoice(id = "v1", name = "Alex", engine = "ELEVENLABS_CLONE", samplePath = "/tmp/alex.wav"),
        )
        val encoded = VoiceCloner.encodeClonedVoices(list)
        val decoded = VoiceCloner.parseClonedVoices(encoded)
        assertEquals(list, decoded)
    }
}
