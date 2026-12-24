package com.phoneuse.app

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.FakeDeviceController
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.FallbackModelClient
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.i18n.Lang
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.ModelAuth
import com.phoneuse.model.ModelOptions
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.security.SecretBox
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Verifies the full app flow runs without ChatGPT sign-in: Gemini defaults, backup keys, and provider fallback. */
class GeminiWithoutChatGptTest {
    private class MemoryPrefs : DataStore<Preferences> {
        val state = MutableStateFlow(emptyPreferences())
        private val lock = Mutex()
        override val data: Flow<Preferences> = state
        override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences =
            lock.withLock { transform(state.value).also { state.value = it } }
    }

    private val box = object : SecretBox {
        override fun seal(plain: String) = plain
        override fun open(sealed: String): String? = sealed
    }

    private val unusedPlanAuth = object : ModelAuth {
        override val baseUrl = "https://unused.invalid/"
        override val unauthorizedMessage = "should never be called"
        override suspend fun headers(): Map<String, String> = error("ChatGPT auth must not be used")
        override suspend fun onUnauthorized(): Boolean = error("ChatGPT auth must not be used")
    }

    private lateinit var geminiServer: MockWebServer
    private lateinit var groqServer: MockWebServer
    private val http = OkHttpClient()
    private var wasKorean = false

    @Before fun setUp() {
        wasKorean = Lang.korean
        Lang.korean = false
        geminiServer = MockWebServer().also { it.start() }
        groqServer = MockWebServer().also { it.start() }
    }

    @After fun tearDown() {
        geminiServer.shutdown()
        groqServer.shutdown()
        Lang.korean = wasKorean
    }

    private fun sse(vararg chunks: String) = MockResponse()
        .setHeader("Content-Type", "text/event-stream")
        .setBody(chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n")

    @Test fun freshInstallDefaultsToGeminiAndNewUpgradesWithoutChatGpt() = runBlocking {
        val settings = SettingsStore(MemoryPrefs(), box)
        assertEquals(AuthMode.GEMINI, settings.authMode.first())
        assertEquals(ModelProviders.GEMINI_DEFAULT, settings.model.first())
        assertEquals(listOf("gemini-2.5-flash-lite", "gemini-flash-latest"), ModelProviders.presets(AuthMode.GEMINI))
        assertFalse(settings.confirmSend.first())
        assertTrue(settings.geminiLive.first())
        assertTrue(settings.voiceAutoSend.first())
        assertEquals(5000L, ToolExecutor.TARGET_WAIT_MS)
        assertEquals(null, settings.chosenBackend(unusedPlanAuth))
    }

    @Test fun agentLoopRunsEndToEndWithGeminiBackupKeyAndGroqFallbackWithoutChatGpt() = runBlocking {
        val settings = SettingsStore(MemoryPrefs(), box)
        val k1 = "AIza-primary-secret-001"
        val k2 = "AIza-backup-secret-002"
        val groqKey = "gsk-fallback-secret-003"
        settings.setProviderKey(AuthMode.GEMINI, k1)
        settings.setGeminiBackupKeys(k2)
        settings.saveCompatibleServer("https://api.groq.com/openai/v1/", groqKey)
        settings.setModel("llama-3.3-70b-versatile", AuthMode.COMPATIBLE)

        val primary = settings.chosenBackend(unusedPlanAuth)!!
        val fallbacks = settings.fallbackBackends(primary)
        assertEquals(AuthMode.GEMINI, primary.mode)
        assertEquals(listOf("Groq"), fallbacks.map { it.displayName })

        // Route the two mock servers with the exact keys resolved by SettingsStore.
        val keys = settings.geminiKeys()
        val geminiClient = ChatCompletionsClient(
            ChatCompletionsClient.Endpoint(geminiServer.url("/v1beta/openai/").toString(), "bad gemini key"),
            keys.first(),
            ModelOptions(primary.selection.main, fast = false, effort = "medium"),
            http,
            backupApiKeys = keys.drop(1),
            onKeySwitch = { next, total -> "Rate limit on Gemini — switching to backup key $next/$total" },
        )
        val groqClient = ChatCompletionsClient(
            ChatCompletionsClient.Endpoint(groqServer.url("/openai/v1/").toString(), "bad groq key"),
            groqKey,
            ModelOptions(fallbacks.first().selection.main, fast = false, effort = "medium"),
            http,
        )
        val model = FallbackModelClient(
            listOf(
                FallbackModelClient.Candidate("Gemini", geminiClient),
                FallbackModelClient.Candidate("Groq", groqClient),
            ),
        )

        // Both Gemini keys return 429; Groq answers via the finish tool.
        geminiServer.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"RESOURCE_EXHAUSTED"}}"""))
        geminiServer.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":{"message":"RESOURCE_EXHAUSTED"}}"""))
        groqServer.enqueue(
            sse(
                """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"finish","arguments":"{\"summary\":\"All done via Groq without ChatGPT!\"}"}}]},"finish_reason":"tool_calls"}]}""",
            ),
        )

        val device = FakeDeviceController(listOf(ScreenSnapshot("com.test.app", 1080, 2400, emptyList())))
        val executor = ToolExecutor(device, FakeUserGate(), confirmSend = settings.confirmSend.first())
        val loop = AgentLoop(model, executor, SteeringQueue())

        val events = loop.run(emptyList(), "Test without ChatGPT", observeFirst = false).toList()

        // Verify exact key rotation and fallback headers.
        assertEquals("Bearer $k1", geminiServer.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer $k2", geminiServer.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer $groqKey", groqServer.takeRequest().getHeader("Authorization"))

        // Verify run-log notes appeared and no raw keys leaked.
        val logs = events.filterIsInstance<AgentEvent.Log>().map { it.text }
        assertEquals(
            listOf(
                "Rate limit on Gemini — switching to backup key 2/2",
                "Rate limit on Gemini — switching to Groq",
            ),
            logs,
        )
        assertTrue(logs.none { it.contains(k1) || it.contains(k2) || it.contains(groqKey) })

        val finished = events.filterIsInstance<AgentEvent.Finished>().single()
        assertEquals("All done via Groq without ChatGPT!", finished.summary)
    }
}
