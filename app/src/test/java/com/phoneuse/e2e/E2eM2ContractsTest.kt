package com.phoneuse.e2e

import com.phoneuse.agent.AgentEvent
import com.phoneuse.agent.AgentLoop
import com.phoneuse.agent.FakeUserGate
import com.phoneuse.agent.SteeringQueue
import com.phoneuse.agent.ToolExecutor
import com.phoneuse.app.SettingsStore
import com.phoneuse.model.ChatCompletionsClient
import com.phoneuse.model.InputItem
import com.phoneuse.model.ModelOptions
import com.phoneuse.model.VisionProfile
import com.phoneuse.screen.CoordinateFormat
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Tier 2: Milestone 2 Contracts — Vision, Tree & Reasoning Token Reduction (Features 5–8).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class E2eM2ContractsTest {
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

    /** Feature 5: Stale UserImage evicted when treeFirst skips screenshot [FAIL_UNTIL_M2] */
    @Test fun f5_staleUserImageEvictedWhenTreeFirstSkipsScreenshot() = runTest {
        val sparse = e2eSparseSnapshot()
        val rich = e2eRichSnapshot("com.google.android.youtube", "Home", "Shorts", "Subscriptions", "You", "Search", "Library")
        val device = E2eFakeDevice(listOf(sparse, sparse, rich))
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, treeFirst = true)
        val model = E2eScriptedModel(
            listOf(
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Done"}""")),
            ),
        )
        val loop = AgentLoop(model, executor, SteeringQueue())

        val events = loop.run(emptyList(), "navigate", observeFirst = true).toList()
        assertEquals(AgentEvent.Finished("Done"), events.last())

        // Step 1 (sparse) should have attached a UserImage.
        assertTrue(
            "Step 1 on sparse screen should send a UserImage",
            model.inputs[0].any { it is InputItem.UserImage },
        )

        // Step 2 (rich screen, treeFirst skipped screenshot) MUST NOT retain Step 1's stale UserImage.
        val step2Images = model.inputs[1].filterIsInstance<InputItem.UserImage>()
        assertTrue(
            "Stale UserImage from Step 1 must be evicted when Step 2's treeFirst screen skips screenshot",
            step2Images.isEmpty(),
        )
    }

    /** Feature 6: First "no visible change" does not force screenshot on rich treeFirst screen, 2nd consecutive falls back [FAIL_UNTIL_M2] */
    @Test fun f6_firstNoVisibleChangeDoesNotForceScreenshotOnRichTreeFirstScreen() {
        val richSnap = e2eRichSnapshot("com.android.settings", "Wi-Fi", "Bluetooth", "Display", "Battery", "Sound")
        val compressed = TreeCompressor.compress(richSnap)
        val device = E2eFakeDevice(listOf(richSnap))
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, treeFirst = true)

        assertTrue(
            "First 'OK (no visible change)' on text-rich treeFirst screen should skip screenshot",
            executor.shouldSkipScreenshot("OK (no visible change)", compressed),
        )
        assertFalse(
            "Second consecutive 'OK (no visible change)' must fall back to Capture.IMAGE",
            executor.shouldSkipScreenshot("OK (no visible change)", compressed),
        )
    }

    /** Feature 7a: Single-pass annotateScreenshot + VisionProfile limits passed to device [PASS_NOW] */
    @Test fun f7_singlePassJpegAndNoDoubleEncodeInAnnotate() = runTest {
        val snap = e2eRichSnapshot()
        val device = E2eFakeDevice(listOf(snap))
        val profile = VisionProfile.of("gemini-2.5-flash-lite")
        val executor = ToolExecutor(device, FakeUserGate(), screenshots = true, treeFirst = false, vision = profile)
        val model = E2eScriptedModel(
            listOf(
                e2eTurn(e2eCall("tap", """{"index":1}""")),
                e2eTurn(e2eCall("finish", """{"summary":"Done"}""")),
            ),
        )

        val events = AgentLoop(model, executor, SteeringQueue()).run(emptyList(), "tap", observeFirst = true).toList()
        assertEquals(AgentEvent.Finished("Done"), events.last())
        val shots = device.calls.count { it == "screenshot()" }
        assertTrue("Expected at least one screenshot, got $shots", shots >= 1)
        assertEquals(shots, device.annotatedCalls.size)
        assertTrue(device.requestedLimits.all { it == profile.limits })
    }

    /** Feature 7b: VisionProfile and TreeCompressor caps tightened for Gemini [FAIL_UNTIL_M2] */
    @Test fun f7_visionProfileAndTreeCompressorCapsTightenedForGemini() {
        val profile = VisionProfile.of("gemini-2.5-flash-lite")
        assertEquals(CoordinateFormat.NORMALIZED_1000, profile.format)
        assertTrue("Expected tightened Gemini maxEdge <= 640, got ${profile.limits.maxEdge}", profile.limits.maxEdge in 1..640)

        val nodes = (1..400).map { i -> e2eButton("Item $i " + "z".repeat(120), 50 + (i % 20) * 100) }
        val compressed = TreeCompressor.compress(ScreenSnapshot("com.test.app", 1080, 2400, nodes))
        assertTrue("Expected compressed elements <= 300, got ${compressed.elements.size}", compressed.elements.size <= 300)
        assertTrue("Display labels must be truncated to <= 80 chars", compressed.labels.values.all { it.length <= 80 })
        assertTrue(compressed.shownText.isNotBlank())
    }

    /** Feature 8: Gemini default reasoning effort eliminates thinking tokens [FAIL_UNTIL_M2] */
    @Test fun f8_geminiDefaultReasoningEffortEliminatesThinkingTokens() = runBlocking {
        assertEquals(
            "Expected SettingsStore.REASONING_EFFORT == \"none\" to eliminate thinking tokens",
            "none",
            SettingsStore.REASONING_EFFORT,
        )

        sseServer.enqueueSse(
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","type":"function","function":{"name":"finish","arguments":"{\"summary\":\"OK\"}"}}]},"finish_reason":"tool_calls"}]}""",
        )
        val client = ChatCompletionsClient(
            endpoint = ChatCompletionsClient.Endpoint(sseServer.url("/v1/"), "Bad key"),
            rawApiKey = "AIza-test-key",
            options = ModelOptions("gemini-2.5-flash-lite", fast = false, effort = SettingsStore.REASONING_EFFORT),
            http = http,
        )
        client.next("Be brief", listOf(InputItem.UserText("hi")), emptyList())

        val reqJson = sseServer.takeRequestJson()
        val sentEffort = reqJson["reasoning_effort"]?.toString()?.trim('"')
        assertEquals("none", sentEffort)
    }
}
