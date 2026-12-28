package com.phoneuse.e2e

import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelOptions
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tier 1: Fast E2E Smoke Tests across core Igris components.
 */
class E2eSmokeTest {
    @get:Rule val langRule = LangRule()

    private lateinit var sseServer: E2eSseServer
    private val http = OkHttpClient()

    @Before fun setUp() {
        sseServer = E2eSseServer().also { it.start() }
    }

    @After fun tearDown() {
        sseServer.shutdown()
        E2eSseServer.shutdownClient(http)
    }

    /** [PASS_NOW] */
    @Test fun smokeGeminiDefaultsAndEndpoint() = runBlocking {
        val settings = SettingsStore(E2eMemoryPrefs(), E2eSecretBox())
        assertEquals(AuthMode.GEMINI, settings.authMode.first())
        assertEquals("gemini-2.5-flash-lite", settings.model.first())
        val endpoint = ModelProviders.endpoint(AuthMode.GEMINI)
        assertNotNull(endpoint)
        assertTrue(endpoint!!.baseUrl.contains("generativelanguage.googleapis.com"))
    }

    /** [PASS_NOW] */
    @Test fun smokeChatCompletionsClientStream() = runBlocking {
        sseServer.enqueueSse(
            """{"choices":[{"delta":{"content":"Opening "}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","type":"function","function":{"name":"finish","arguments":"{\"summary\":\"Done\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )

        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Invalid key"),
            rawApiKey = "AIza-test-key-001",
            options = ModelOptions(model = "gemini-2.5-flash-lite", fast = false, effort = "low"),
            http = http,
        )

        val deltas = StringBuilder()
        val turn = client.next(
            instructions = "Be concise.",
            input = listOf(InputItem.UserText("Say hi")),
            tools = emptyList(),
            onTextDelta = { deltas.append(it) },
        )

        val req = sseServer.takeRequest()
        assertEquals("POST", req.method)
        assertTrue(req.path!!.endsWith("/chat/completions"))
        assertEquals("Bearer AIza-test-key-001", req.getHeader("Authorization"))
        assertEquals("Opening ", deltas.toString())
        assertEquals("finish", turn.calls.single().name)
    }

    /** [PASS_NOW] */
    @Test fun smokeAgentLoopBasicRun() = runTest {
        val device = E2eFakeDevice(listOf(e2eRichSnapshot())).apply {
            apps = listOf(AppInfo("com.google.android.youtube", "YouTube"))
        }
        val model = E2eScriptedModel(
            listOf(
                e2eTurn(e2eCall("open_app", """{"name":"YouTube"}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Opened YouTube"}""")),
            ),
        )
        val executor = ToolExecutor(device, FakeUserGate())
        val loop = AgentLoop(model, executor, SteeringQueue())

        val events = loop.run(emptyList(), "open youtube", observeFirst = false).toList()

        assertTrue(events.any { it is AgentEvent.Thinking })
        assertTrue(events.any { it is AgentEvent.DeviceUse })
        assertTrue(events.any { it is AgentEvent.Acting })
        assertEquals(AgentEvent.Finished("Opened YouTube"), events.last())
        assertEquals(listOf("com.google.android.youtube" to false), device.launchedApps)
    }

    /** [PASS_NOW] */
    @Test fun smokeToolExecutorSpecsPinIntact() {
        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val executor = ToolExecutor(device, FakeUserGate())
        val names = executor.specs.map { it.name }.toSet()
        assertTrue(executor.specs.isNotEmpty())
        assertTrue("tap" in names)
        assertTrue("open_uri" in names)
        assertTrue("open_app" in names)
        assertTrue("finish" in names)
    }

    /** [FAIL_UNTIL_M4] */
    @Test fun smokeLocalCommandRouterYouTubeLaunch() {
        val apps = listOf(AppInfo("com.google.android.youtube", "YouTube"))
        val route = LocalCommandRouterBridge.tryRoute("open youtube", apps)
        assertNotNull("Expected LocalCommandRouter to handle 'open youtube'", route)
        assertTrue("Expected stayInApp == true", route!!.stayInApp)
    }
}
