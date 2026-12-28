package com.phoneuse.e2e

import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.ModelRetry
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.chat.Attachment
import com.phoneuse.chat.ChatMessage
import com.phoneuse.chat.HistoryBuilder
import com.phoneuse.chat.ImageBudget
import com.phoneuse.chat.MessageRole
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelException
import com.phoneuse.model.ModelOptions
import com.phoneuse.model.ModelStatusObserver
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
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
 * Tier 3: End-to-End Integration Flows spanning multiple subsystems.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class E2eIntegrationFlowsTest {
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

    /** Flow A: YouTube search 3-hr daily use case (0-LLM fast-path + lean fallback) [FAIL_UNTIL_M4] */
    @Test fun flowA_youtubeSearch3HrDailyUseCase() = runBlocking {
        val apps = listOf(AppInfo("com.google.android.youtube", "YouTube"))
        val route = LocalCommandRouterBridge.tryRoute("open yt and search cooking videos", apps)
        assertNotNull("Fast-path should match 'open yt and search cooking videos'", route)
        val routeUri = route!!.uri.orEmpty()
        assertTrue(routeUri.contains("cooking+videos") || routeUri.contains("cooking%20videos"))
        assertTrue(route.stayInApp)

        // Part 2: Non-routed follow-up via ChatCompletionsClient -> AgentLoop -> ToolExecutor -> open_uri
        sseServer.enqueueSse(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"open_uri","arguments":"{\"uri\":\"https://www.youtube.com/results?search_query=pasta+recipe\",\"risk\":\"none\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        sseServer.enqueueSse(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c2","type":"function","function":{"name":"finish","arguments":"{\"summary\":\"Opened pasta recipe search\",\"stay_in_app\":true}"}}]},"finish_reason":"tool_calls"}]}""",
        )

        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = "AIza-test-key",
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = "none"),
            http = http,
        )
        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val executor = ToolExecutor(device, FakeUserGate(), treeFirst = true)
        val loop = AgentLoop(client, executor, SteeringQueue(), describePreviousStep = false)

        val events = loop.run(emptyList(), "find a pasta recipe video on youtube", observeFirst = false).toList()
        assertEquals(AgentEvent.Finished("Opened pasta recipe search", stayInApp = true), events.last())
        assertTrue(device.openedUris.any { it.contains("pasta+recipe") || it.contains("pasta%20recipe") })
        val reqJson = sseServer.takeRequestJson()
        assertEquals("none", reqJson["reasoning_effort"]?.toString()?.trim('"'))
    }

    /** Flow B: Multi-step treeFirst evicts stale images, skips 1st no-change shot, falls back on 2nd [FAIL_UNTIL_M2] */
    @Test fun flowB_treeFirstMultiStepEvictsStaleImagesAndSkipsNoChangeShot() = runTest {
        val sparse = e2eSparseSnapshot()
        val rich = e2eRichSnapshot("com.google.android.youtube", "Home", "Shorts", "Subscriptions", "You", "Search", "Library")
        val device = E2eFakeDevice(listOf(sparse, sparse, rich, rich, rich))
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, treeFirst = true)
        val model = E2eScriptedModel(
            listOf(
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Done"}""")),
            ),
        )
        val loop = AgentLoop(model, executor, SteeringQueue())

        val events = loop.run(emptyList(), "navigate", observeFirst = true).toList()
        assertEquals(AgentEvent.Finished("Done"), events.last())

        // Step 1 attached UserImage; Step 2 (rich treeFirst) must evict it.
        // Step 3 (1st no visible change) skips screenshot; Step 4 (2nd consecutive) falls back to screenshot.
        assertTrue(model.inputs[0].any { it is InputItem.UserImage })
        assertTrue("Stale UserImage must be evicted on Step 2", model.inputs[1].none { it is InputItem.UserImage })
        assertEquals(2, device.calls.count { it == "screenshot()" })
    }

    /** Flow C: Gemini 429 quota exhaustion rotates key then fails fast without leaking keys [FAIL_UNTIL_M1] */
    @Test fun flowC_gemini429QuotaExhaustionRotatesKeyThenFailsFast() = runBlocking {
        val k1 = "AIza-primary-secret-key-111"
        val k2 = "AIza-backup-secret-key-222"
        sseServer.enqueue429("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota"}}""")
        sseServer.enqueue429("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota"}}""")

        val notes = mutableListOf<String>()
        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = k1,
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = "low"),
            http = http,
            backupApiKeys = listOf(k2),
            onKeySwitch = { next, total -> "Rate limit on Gemini — switching to backup key $next/$total" },
        )

        var thrown: ModelException? = null
        withContext(ModelStatusObserver { notes += it }) {
            try {
                ModelRetry.call {
                    client.next("Be brief", listOf(InputItem.UserText("hi")), emptyList())
                }
            } catch (e: ModelException) {
                thrown = e
            }
        }

        assertNotNull(thrown)
        assertEquals("Bearer $k1", sseServer.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer $k2", sseServer.takeRequest().getHeader("Authorization"))
        assertEquals(0, sseServer.server.requestCount - 2)
        assertTrue("Expected quota usageLimit(thrown) == true", ModelRetry.usageLimit(thrown!!))
        assertTrue(notes.any { it.contains("backup key 2/2") })
        assertTrue(notes.none { it.contains(k1) || it.contains(k2) })
        val userMsg = ModelRetry.message(thrown)
        assertFalse(userMsg.contains(k1) || userMsg.contains(k2))
    }

    /** Flow C2: Gemini 429 on primary key rotates to backup key and succeeds with 200 SSE [PASS_NOW] */
    @Test fun flowC2_gemini429RotatesToBackupKeyAndSucceeds() = runBlocking {
        val k1 = "AIza-primary-key-111"
        val k2 = "AIza-backup-key-222"
        sseServer.enqueue429("""{"error":{"code":429,"status":"RESOURCE_EXHAUSTED","message":"You exceeded your current quota"}}""")
        sseServer.enqueueSse(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"finish","arguments":"{\"summary\":\"Rotated ok\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )

        val notes = mutableListOf<String>()
        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = k1,
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = "low"),
            http = http,
            backupApiKeys = listOf(k2),
            onKeySwitch = { next, total -> "Rate limit on Gemini — switching to backup key $next/$total" },
        )

        val turn = withContext(ModelStatusObserver { notes += it }) {
            ModelRetry.call {
                client.next("Be brief", listOf(InputItem.UserText("hi")), emptyList())
            }
        }

        assertEquals("finish", turn.calls.single().name)
        assertEquals("Bearer $k1", sseServer.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer $k2", sseServer.takeRequest().getHeader("Authorization"))
        assertTrue(notes.any { it.contains("backup key 2/2") })
        assertTrue(notes.none { it.contains(k1) || it.contains(k2) })
    }

    /** Flow D: Long conversation history + image retention + 10-step AgentLoop compaction [PASS_NOW] */
    @Test fun flowD_longConversationHistoryAndLoopCompaction() = runTest {
        val messages = (1..30).map { i ->
            val atts = when (i) {
                1 -> listOf(Attachment.image("/img/old.jpg"))
                29 -> listOf(Attachment.image("/img/recent.jpg"))
                else -> emptyList()
            }
            ChatMessage(
                id = i.toLong(),
                conversationId = 1L,
                role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                text = "Message $i " + "payload ".repeat(40),
                steps = emptyList(),
                createdAt = i.toLong(),
                attachments = atts,
            )
        }
        val budget = ImageBudget(remaining = 3_500_000)
        val history = HistoryBuilder.build(
            messages,
            maxChars = 4_000,
            loadImage = budget.load { InputItem.UserImage("img:${it.file}") },
        )
        assertTrue("Expected HistoryBuilder to truncate 30 messages, got ${history.size}", history.size < 30)
        assertFalse("Oldest message should be dropped", history.any { it.toString().contains("Message 1 ") })
        assertTrue("Newest message should be kept", history.last().toString().contains("Message 30"))
        val retainedImages = history.filterIsInstance<InputItem.UserText>().flatMap { it.images }
        assertEquals("Only recent UserImage should be retained", listOf("img:/img/recent.jpg"), retainedImages.map { it.base64 })

        val longLabels = (1..10).map { i -> "Button $i " + "label ".repeat(10) }.toTypedArray()
        val device = E2eFakeDevice(listOf(e2eRichSnapshot("com.test.app", *longLabels)))
        val script = buildList {
            repeat(9) { add(e2eTurn(e2eCall("tap", """{"index":1}"""))) }
            add(e2eTurn(e2eCall("finish", """{"summary":"10 steps complete"}""")))
        }
        val model = E2eScriptedModel(script)
        val loop = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue(), inputBudgetChars = 4_000)

        val events = loop.run(history, "finish 10 steps", observeFirst = true).toList()
        assertEquals(AgentEvent.Finished("10 steps complete"), events.last())
        assertEquals(10, model.calls)
        assertTrue(
            "AgentLoop must compact tool outputs under inputBudgetChars = 4_000",
            model.inputs.last().any { it is InputItem.FunctionOutput && it.output.contains("[…trimmed]") },
        )
    }
}
