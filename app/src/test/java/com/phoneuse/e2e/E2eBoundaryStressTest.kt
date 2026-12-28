package com.phoneuse.e2e

import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.AppInfo
import com.phoneuse.agent.FakeUserGate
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
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tier 4: Boundary, Edge-Case & Stress Tests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class E2eBoundaryStressTest {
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
    @Test fun stressTreeCompressor500NodesAndLongLabels() {
        val nodes = (1..500).map { i ->
            e2eButton("Button-$i-" + "A".repeat(240), y = 40 + (i % 25) * 80)
        }
        val compressed = TreeCompressor.compress(ScreenSnapshot("com.stress.app", 1080, 2400, nodes))
        assertTrue("Expected <= 300 elements, got ${compressed.elements.size}", compressed.elements.size <= 300)
        assertTrue(compressed.shownText.length < 40_000)
        assertTrue("Display labels must be truncated to <= 80 chars", compressed.labels.values.all { it.length <= 80 })
    }

    /** [PASS_NOW] */
    @Test fun stressHistoryBuilder50MessagesAndImageBudget() {
        var attachmentCounter = 0
        val messages = (1..50).map { i ->
            val atts = if (i in listOf(45, 47, 49)) listOf(Attachment.image("/img/${++attachmentCounter}.jpg")) else emptyList()
            ChatMessage(
                id = i.toLong(),
                conversationId = 1L,
                role = if (i % 2 == 1) MessageRole.USER else MessageRole.ASSISTANT,
                text = "Msg $i",
                steps = emptyList(),
                createdAt = i.toLong(),
                attachments = atts,
            )
        }
        val budget = ImageBudget(remaining = 3_500_000)
        var loadCalls = 0
        val loader = budget.load {
            loadCalls++
            InputItem.UserImage("B".repeat(2_000_000))
        }
        val items = HistoryBuilder.build(messages, maxChars = 24_000, loadImage = loader)
        val imageCount = items.filterIsInstance<InputItem.UserText>().sumOf { it.images.size }
        assertTrue("Expected loadImage called >= 2 times to exercise ImageBudget, got $loadCalls", loadCalls >= 2)
        assertEquals("ImageBudget (3.5M) must allow 1st 2M image and reject 2nd 2M image", 1, imageCount)
    }

    /** [PASS_NOW] */
    @Test fun boundaryChatCompletions429MalformedHeadersAndKeyMasking() = runBlocking {
        sseServer.enqueue429(
            body = "",
            headers = mapOf("Retry-After" to "not-a-number", "retry-after-ms" to "-500"),
        )
        val primaryKey = "AIza-super-secret-primary-999"
        val backupKey = "AIza-super-secret-backup-888"
        sseServer.enqueueJsonError(401, """{"error":{"message":"invalid key"}}""")

        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = primaryKey,
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = "low"),
            http = http,
            backupApiKeys = listOf(backupKey),
        )

        var thrown: ModelException? = null
        try {
            client.next("Be brief", listOf(InputItem.UserText("hi")), emptyList())
        } catch (e: ModelException) {
            thrown = e
        }

        assertNotNull(thrown)
        val msg = thrown!!.message.orEmpty()
        assertFalse("Primary key must never leak in error message", msg.contains(primaryKey))
        assertFalse("Backup key must never leak in error message", msg.contains(backupKey))
    }

    /** [FAIL_UNTIL_M4] */
    @Test fun boundaryLocalCommandRouterRejectsAmbiguousOrMultiStepRequests() {
        val apps = listOf(
            AppInfo("com.google.android.youtube", "YouTube"),
            AppInfo("com.android.settings", "Settings"),
        )
        assertNull(LocalCommandRouterBridge.tryRoute("", apps))
        assertNull(LocalCommandRouterBridge.tryRoute("   ", apps))
        assertNull(LocalCommandRouterBridge.tryRoute("open youtube", apps, packageInstalled = { false }))
        assertNull(LocalCommandRouterBridge.tryRoute("open youtube, search lofi, and send the link to Mom", apps))
        assertNull(LocalCommandRouterBridge.tryRoute("open settings and turn off wifi", apps))
    }

    /** [FAIL_UNTIL_M4] */
    @Test fun boundaryLocalCommandRouterUrlEncodesSpecialChars() {
        val apps = listOf(AppInfo("com.google.android.youtube", "YouTube"))
        val route = LocalCommandRouterBridge.tryRoute("open youtube and search c++ & kotlin #1", apps)
        assertNotNull(route)
        val uri = route!!.uri.orEmpty()
        assertTrue("Expected URL-encoded query in '$uri'", uri.contains("c%2B%2B") && uri.contains("%26") && uri.contains("%231"))
    }

    /** [PASS_NOW] */
    @Test fun stressAgentLoopCancellationMidStreamCleansUp() = runTest {
        val device = E2eFakeDevice(listOf(e2eRichSnapshot()))
        val model = E2eScriptedModel(
            script = listOf(e2eTurn(e2eCall("finish", """{"summary":"Should not reach"}"""))),
            delayMs = 5_000L,
        )
        val loop = AgentLoop(model, ToolExecutor(device, FakeUserGate()), SteeringQueue())

        var caughtCancel = false
        val job = launch {
            try {
                loop.run(emptyList(), "slow task", observeFirst = false).collect()
            } catch (_: CancellationException) {
                caughtCancel = true
            }
        }
        advanceTimeBy(100L)
        job.cancel()
        job.join()

        assertTrue("Expected CancellationException to propagate", caughtCancel)
        assertEquals(1, model.endRunCount)
    }
}
