package com.phoneuse.agent

import com.phoneuse.i18n.Lang
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelClient
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelStatusObserver
import com.phoneuse.model.ModelTurn
import com.phoneuse.model.ToolSpec
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class FallbackModelClientTest {
    private var wasKorean = false

    @Before fun setUp() {
        wasKorean = Lang.korean
        Lang.korean = false
    }

    @After fun tearDown() {
        Lang.korean = wasKorean
    }

    private class ScriptedClient(private vararg val actions: () -> ModelTurn) : ModelClient {
        var calls = 0
        override suspend fun next(
            instructions: String,
            input: List<InputItem>,
            tools: List<ToolSpec>,
            onTextDelta: (String) -> Unit,
        ): ModelTurn {
            val action = actions.getOrNull(calls++) ?: actions.last()
            return action()
        }
    }

    @Test fun switchesImmediatelyOn429EmitsStatusNoteAndRemembersFallback() = runBlocking {
        val gemini = ScriptedClient({ throw ModelException(429, "RESOURCE_EXHAUSTED") })
        val groq = ScriptedClient(
            { ModelTurn("from-groq-1", emptyList(), null) },
            { ModelTurn("from-groq-2", emptyList(), null) },
        )
        val fallback = FallbackModelClient(
            listOf(
                FallbackModelClient.Candidate("Gemini", gemini),
                FallbackModelClient.Candidate("Groq", groq),
            ),
        )
        val notes = mutableListOf<String>()
        var resets = 0
        withContext(ModelStatusObserver { notes += it }) {
            val first = fallback.nextWithRetry("sys", emptyList(), emptyList(), {}, {}, { resets++ }, kotlin.random.Random(0))
            assertEquals("from-groq-1", first.text)
            val second = fallback.nextWithRetry("sys", emptyList(), emptyList(), {}, {}, { resets++ }, kotlin.random.Random(0))
            assertEquals("from-groq-2", second.text)
        }
        assertEquals(1, gemini.calls)
        assertEquals(2, groq.calls)
        assertEquals(1, resets)
        assertEquals("Groq", fallback.activeName)
        assertEquals(listOf("Rate limit on Gemini — switching to Groq"), notes)
    }

    @Test fun switchesOnQuotaExceededWithout429Status() = runBlocking {
        val gemini = ScriptedClient({ throw ModelException(400, "quota exceeded: RESOURCE_EXHAUSTED") })
        val openRouter = ScriptedClient({ ModelTurn("ok", emptyList(), null) })
        val notes = mutableListOf<String>()
        val fallback = FallbackModelClient(
            listOf(
                FallbackModelClient.Candidate("Gemini", gemini),
                FallbackModelClient.Candidate("OpenRouter", openRouter),
            ),
            onStatus = { notes += it },
        )
        val turn = fallback.next("sys", emptyList(), emptyList())
        assertEquals("ok", turn.text)
        assertEquals(1, gemini.calls)
        assertEquals(1, openRouter.calls)
        assertEquals(1, notes.size)
        assertTrue(notes.single().contains("Gemini") && notes.single().contains("OpenRouter"))
    }

    @Test fun nonRateLimitClientErrorDoesNotFallBack() = runBlocking {
        val gemini = ScriptedClient({ throw ModelException(400, "invalid request payload") })
        val groq = ScriptedClient({ ModelTurn("should-not-run", emptyList(), null) })
        val fallback = FallbackModelClient(
            listOf(
                FallbackModelClient.Candidate("Gemini", gemini),
                FallbackModelClient.Candidate("Groq", groq),
            ),
        )
        try {
            fallback.next("sys", emptyList(), emptyList())
            fail("expected ModelException")
        } catch (e: ModelException) {
            assertEquals(400, e.status)
        }
        assertEquals(1, gemini.calls)
        assertEquals(0, groq.calls)
    }
}
