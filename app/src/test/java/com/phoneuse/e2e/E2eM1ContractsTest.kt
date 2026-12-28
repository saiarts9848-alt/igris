package com.phoneuse.e2e

import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.LookupPlanner
import com.phoneuse.agent.ModelRetry
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.app.AgentRunner
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.chat.ChatMessage
import com.phoneuse.chat.HistoryBuilder
import com.phoneuse.chat.MessageRole
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelOptions
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tier 2: Milestone 1 Contracts — Request & Retry Efficiency (Features 1–4).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class E2eM1ContractsTest {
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

    /** Feature 1: Disable Speculation restarts on Gemini [PASS_NOW] */
    @Test fun f1_speculationRestartsDisabledOnGemini() = runTest {
        val cfg = AgentRunner.loopConfigFor(AuthMode.GEMINI)
        assertFalse("Gemini loopConfigFor must disable speculation", cfg.speculation)

        val changed = e2eRichSnapshot(labels = arrayOf("New Screen", "Watch", "Share", "Save"))
        var polled = false
        val device = E2eFakeDevice(listOf(e2eRichSnapshot())).apply {
            quickWindowMs = 1000L
            liveHash = { polled = true; 42 }
            snapshotHook = { s -> if (polled) changed.also { polled = false } else s }
        }
        val model = E2eScriptedModel(
            script = listOf(
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Done"}""")),
            ),
            delayMs = 500L,
        )
        val executor = ToolExecutor(device, FakeUserGate())
        val loop = AgentLoop(model, executor, SteeringQueue(), enableSpeculation = cfg.speculation)

        val events = loop.run(emptyList(), "tap first button", observeFirst = true).toList()

        assertEquals(AgentEvent.Finished("Done"), events.last())
        assertEquals(
            "Speculation should be disabled on Gemini/lean mode so screen changes mid-stream do not restart calls",
            2,
            model.calls,
        )
        assertFalse(events.any { it is AgentEvent.TextReset })
    }

    /** Feature 2: Disable LookupPlanner on Gemini [PASS_NOW] */
    @Test fun f2_lookupPlannerNotInvokedWhenDisabledForGemini() = runBlocking {
        val settings = SettingsStore(E2eMemoryPrefs(), E2eSecretBox())
        assertEquals(AuthMode.GEMINI, settings.authMode.first())
        assertEquals("gemini-2.5-flash-lite", ModelProviders.lightModel(AuthMode.GEMINI))

        val cfg = AgentRunner.loopConfigFor(AuthMode.GEMINI)
        assertFalse("Gemini loopConfigFor must disable LookupPlanner", cfg.allowLookupPlanner)

        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val model = E2eScriptedModel(listOf(e2eTurn(e2eCall("finish", """{"summary":"Checked"}"""))))
        val loop = AgentLoop(
            model = model,
            executor = ToolExecutor(device, FakeUserGate()),
            steering = SteeringQueue(),
            enablePlans = true,
            lookupModel = if (cfg.allowLookupPlanner) E2eScriptedModel(emptyList()) else null,
        )

        val events = loop.run(emptyList(), "check my data usage", observeFirst = false).toList()
        assertEquals(AgentEvent.Finished("Checked"), events.last())
        assertEquals(1, model.calls)
        assertFalse(LookupPlanner.NAME in model.toolNames.first())
    }

    /** Feature 3a: Gemini quota errors stop retries immediately [FAIL_UNTIL_M1] */
    @Test fun f3_geminiQuotaErrorsStopRetriesImmediately() = runTest {
        val quotaError = ModelException(
            status = 429,
            message = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota"}}""",
            code = "RESOURCE_EXHAUSTED",
        )
        assertTrue("Expected usageLimit(quotaError) == true", ModelRetry.usageLimit(quotaError))
        assertFalse("Expected shouldRetry(quotaError, 0) == false", ModelRetry.shouldRetry(quotaError, 0))

        var attempts = 0
        try {
            ModelRetry.call<Unit> {
                attempts++
                throw quotaError
            }
        } catch (_: ModelException) {
            // Expected fast-fail
        }
        assertEquals("Quota exhaustion must abort after 1 attempt with 0 retries", 1, attempts)
    }

    /** Feature 3b: ChatCompletionsClient parses Retry-After and error.code on 429 [FAIL_UNTIL_M1] */
    @Test fun f3_chatCompletionsParsesRetryAfterAndErrorCodeOn429() = runBlocking {
        sseServer.enqueue429(
            body = """{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota"}}""",
            headers = mapOf("Retry-After" to "5"),
        )
        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = "AIza-test-key",
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = "low"),
            http = http,
        )

        var thrown: ModelException? = null
        try {
            client.next("Be brief", listOf(InputItem.UserText("hi")), emptyList())
        } catch (e: ModelException) {
            thrown = e
        }

        assertNotNull(thrown)
        assertEquals(429, thrown!!.status)
        assertTrue("Expected retryAfterMs >= 5000, got ${thrown.retryAfterMs}", (thrown.retryAfterMs ?: 0L) >= 5000L)
        assertEquals("RESOURCE_EXHAUSTED", thrown.code)
    }

    /** Feature 4a: HistoryBuilder lean budget & describePreviousStep = false [PASS_NOW] */
    @Test fun f4_historyBuilderLeanBudgetDropsOldTurns() = runTest {
        val cfg = AgentRunner.loopConfigFor(AuthMode.GEMINI)
        assertEquals(HistoryBuilder.GEMINI_MAX_CHARS, cfg.historyMaxChars)
        assertEquals(AgentLoop.GEMINI_INPUT_BUDGET_CHARS, cfg.inputBudgetChars)
        assertFalse(cfg.describePreviousStep)
        assertTrue(HistoryBuilder.GEMINI_MAX_CHARS < HistoryBuilder.DEFAULT_MAX_CHARS)
        assertTrue(AgentLoop.GEMINI_INPUT_BUDGET_CHARS < AgentLoop.INPUT_BUDGET_CHARS)

        val messages = (1..16).map { i ->
            ChatMessage(
                id = i.toLong(),
                conversationId = 1L,
                role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                text = "Turn $i: " + "x".repeat(650),
                steps = emptyList(),
                createdAt = i.toLong(),
            )
        }

        val built = HistoryBuilder.build(messages, maxChars = cfg.historyMaxChars)
        val totalChars = built.sumOf {
            when (it) {
                is InputItem.UserText -> it.text.length
                is InputItem.AssistantText -> it.text.length
                else -> 0
            }
        }
        assertTrue("Expected totalChars <= ${cfg.historyMaxChars}, got $totalChars", totalChars <= cfg.historyMaxChars)
        assertTrue("Oldest turn should be dropped", built.none { it.toString().contains("Turn 1:") })
        assertTrue(built.last().toString().contains("Turn 16"))

        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val model = E2eScriptedModel(
            listOf(
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Done"}""")),
            ),
        )
        val loop = AgentLoop(
            model = model,
            executor = ToolExecutor(device, FakeUserGate()),
            steering = SteeringQueue(),
            inputBudgetChars = cfg.inputBudgetChars,
            describePreviousStep = cfg.describePreviousStep,
        )
        loop.run(built, "tap A", observeFirst = true).toList()

        assertFalse("step_note should be omitted when describePreviousStep = false", "step_note" in model.toolNames.first())
    }

    /** Feature 4b: AgentLoop compacts input under lean inputBudgetChars [PASS_NOW] */
    @Test fun f4_agentLoopCompactsInputUnderLeanBudget() = runTest {
        val longLabels = (1..10).map { i -> "Option $i " + "detail ".repeat(8) }.toTypedArray()
        val device = E2eFakeDevice(listOf(e2eRichSnapshot("com.test.app", *longLabels)))
        val script = buildList {
            repeat(8) { add(e2eTurn(e2eCall("tap", """{"index":1}"""))) }
            add(e2eTurn(e2eCall("finish", """{"summary":"Compacted"}""")))
        }
        val model = E2eScriptedModel(script)
        val loop = AgentLoop(
            model = model,
            executor = ToolExecutor(device, FakeUserGate()),
            steering = SteeringQueue(),
            inputBudgetChars = 2_500,
            describePreviousStep = false,
        )

        val events = loop.run(emptyList(), "repeat tap", observeFirst = true).toList()
        assertEquals(AgentEvent.Finished("Compacted"), events.last())
        assertTrue(model.inputs.last().any {
            it is InputItem.FunctionOutput && it.output.contains("[…trimmed]")
        })
    }
}
