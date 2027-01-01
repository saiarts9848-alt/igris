package com.phoneuse.voice

import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.LocalCommandRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IgrisVoiceServiceTest {

    @Test fun wakePhraseDetectionAndInlineCommandExtraction() {
        val bare = IgrisVoiceService.parseWakeUtterance("Igris")
        assertNotNull(bare)
        assertEquals("", bare!!.command)

        val hey = IgrisVoiceService.parseWakeUtterance("Hey Igris, open youtube")
        assertNotNull(hey)
        assertEquals("open youtube", hey!!.command)

        val ok = IgrisVoiceService.parseWakeUtterance("OK Igris turn on flashlight")
        assertNotNull(ok)
        assertEquals("turn on flashlight", ok!!.command)

        val hi = IgrisVoiceService.parseWakeUtterance("Hi Igress, play music on spotify")
        assertNotNull(hi)
        assertEquals("play music on spotify", hi!!.command)

        assertNull(IgrisVoiceService.parseWakeUtterance("open youtube without wake word"))
        assertNull(IgrisVoiceService.parseWakeUtterance("   "))
    }

    @Test fun wakeGrammarContainsWakePhrasesAndCoreCommands() {
        val g = IgrisVoiceService.WAKE_GRAMMAR_JSON
        assertTrue(g.contains("\"igris\""))
        assertTrue(g.contains("\"hey igris\""))
        assertTrue(g.contains("\"ok igris\""))
        assertTrue(g.contains("\"turn on flashlight\""))
        assertTrue(g.contains("\"open youtube\""))
    }

    @Test fun wakeCommandRoutesLocallyWithZeroLlmTokens() {
        val apps = listOf(AppInfo("com.google.android.youtube", "YouTube"))
        val wake = IgrisVoiceService.parseWakeUtterance("hey igris open youtube")!!
        val route = LocalCommandRouter.tryRoute(wake.command, apps)
        assertNotNull(route)
        assertEquals("com.google.android.youtube", route!!.packageName)
        assertTrue(route.stayInApp)
    }

    @Test fun shortConfirmationTrimsMarkdownAndCapsLength() {
        assertEquals("Flashlight turned on.", IgrisVoiceService.shortConfirmation("**Flashlight turned on.** Extra details here."))
        assertEquals("Done", IgrisVoiceService.shortConfirmation("   "))
        val longText = "Opening YouTube and searching for " + "very long query ".repeat(20)
        val shortened = IgrisVoiceService.shortConfirmation(longText)
        assertTrue(shortened.length <= IgrisVoiceService.MAX_SPOKEN_CHARS)
        assertTrue(shortened.endsWith("…"))
    }

    @Test fun vadSilenceGatingAndScreenOffTimeoutConstants() {
        fun pcm(amp: Short, samples: Int = 1600): ByteArray {
            val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(samples) { buf.putShort(amp) }
            return buf.array()
        }
        assertTrue(IgrisVoiceService.computeRms(pcm(50)) < IgrisVoiceService.VAD_RMS_THRESHOLD)
        assertTrue(IgrisVoiceService.computeRms(pcm(1500)) >= IgrisVoiceService.VAD_RMS_THRESHOLD)
        assertEquals(30_000L, IgrisVoiceService.SCREEN_OFF_STOP_MS)
        assertEquals(16_000, IgrisVoiceService.SAMPLE_RATE)
    }
}
