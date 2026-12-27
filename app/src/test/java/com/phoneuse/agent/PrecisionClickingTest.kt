package com.phoneuse.agent

import com.phoneuse.model.InputItem
import com.phoneuse.model.VisionProfile
import com.phoneuse.screen.Bounds
import com.phoneuse.screen.CoordinateFormat
import com.phoneuse.screen.ImageSize
import com.phoneuse.screen.MarkBox
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.NodeMatch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrecisionClickingTest {
    private fun button(
        text: String,
        bounds: Bounds = Bounds(100, 200, 300, 280),
        viewId: String? = null,
        desc: String? = null,
    ) = UiNode(
        windowId = 1,
        path = listOf(0, bounds.top),
        className = "android.widget.Button",
        text = text,
        contentDescription = desc,
        hint = null,
        viewId = viewId,
        bounds = bounds,
        clickable = true,
    )

    private fun snap(vararg nodes: UiNode, pkg: String = "com.app") =
        ScreenSnapshot(pkg, 1080, 2400, nodes.toList())

    private fun call(tool: String, args: String) =
        InputItem.FunctionCall("c1", tool, declared(tool, args))

    @Test fun screenshotsSentToModelAreAnnotatedWithSetOfMarkBoxes() = runTest {
        val page = snap(
            button("Send", Bounds(100, 200, 300, 400)),
            button("Cancel", Bounds(500, 600, 900, 800)),
        )
        val dev = FakeDeviceController(listOf(page)).apply {
            imageSize = ImageSize(540, 1200)
            annotateHook = { _, _, boxes -> byteArrayOf(99, boxes.size.toByte()) }
        }
        val ex = ToolExecutor(dev, FakeUserGate())

        val obs = ex.observe()
        assertEquals(1, dev.annotatedCalls.size)
        assertEquals(
            listOf(
                MarkBox(1, 50, 100, 150, 200),
                MarkBox(2, 250, 300, 450, 400),
            ),
            dev.annotatedCalls.single(),
        )
        assertEquals(listOf<Byte>(99, 2), obs.screenshot?.toList())

        // Disabled screenshots and tree-first skipped screenshots do not invoke annotateScreenshot.
        val noShotDev = FakeDeviceController(listOf(page))
        ToolExecutor(noShotDev, FakeUserGate(), screenshots = false).observe()
        assertTrue(noShotDev.annotatedCalls.isEmpty())

        val rich = snap(
            button("A", Bounds(10, 100, 200, 180)),
            button("B", Bounds(10, 200, 200, 280)),
            button("C", Bounds(10, 300, 200, 380)),
            button("D", Bounds(10, 400, 200, 480)),
        )
        val treeFirstDev = FakeDeviceController(listOf(rich))
        ToolExecutor(treeFirstDev, FakeUserGate(), treeFirst = true).observe()
        assertTrue(treeFirstDev.annotatedCalls.isEmpty())
    }

    @Test fun indexedTapAndLongPressUseLiveBoundsCenterWhenClickFails() = runTest {
        val btn = button("Continue", Bounds(100, 200, 300, 280))
        val page = snap(btn)
        val dev = FakeDeviceController(listOf(page)).apply {
            clickWorks = false
            // Layout drifted 60px downward right before touch dispatch.
            liveBoundsHook = { node ->
                if (node === btn) Bounds(100, 260, 300, 340) else node.bounds
            }
        }
        val ex = ToolExecutor(dev, FakeUserGate())
        val seen = TreeCompressor.compress(page)

        val tapRes = ex.execute(call("tap", """{"index":1}"""), seen)
        assertTrue(tapRes.output, tapRes.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("tap(200,300)"))

        val lpRes = ex.execute(call("long_press", """{"index":1}"""), seen)
        assertTrue(lpRes.output, lpRes.output.startsWith("OK"))
        assertTrue(dev.calls.toString(), dev.calls.contains("longPress(200,300)"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun clickSuccessProbesAfter400msAndTapsLiveBoundsIfScreenUnchanged() = runTest {
        val btn = button("Submit", Bounds(100, 200, 300, 280))
        val page = snap(btn)
        var liveCalls = 0
        val dev = FakeDeviceController(listOf(page)).apply {
            clickWorks = true
            liveBoundsHook = {
                liveCalls++
                Bounds(120, 240, 320, 320)
            }
        }
        val ex = ToolExecutor(dev, FakeUserGate())
        val seen = checkNotNull(ex.observe().screen)
        dev.calls.clear()
        val start = testScheduler.currentTime
        val res = ex.execute(call("tap", """{"index":1}"""), seen)

        assertEquals(ToolExecutor.CLICK_VERIFY_MS, testScheduler.currentTime - start)
        assertEquals(1, liveCalls)
        assertTrue(dev.calls.contains("click(Submit)"))
        assertEquals(1, dev.calls.count { it == "tap(220,280)" })
        assertEquals(1, dev.calls.count { it == "screenshot()" })
        assertTrue(res.output, res.output.startsWith("OK (no visible change)"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun clickSuccessDoesNotFallbackTapWhenScreenChangedWithinVerifyWindow() = runTest {
        val before = snap(button("Submit", Bounds(100, 200, 300, 280)))
        val after = snap(button("Done", Bounds(100, 200, 300, 280)))
        val inner = FakeDeviceController(listOf(before, after)).apply { clickWorks = true }
        val dev = object : DeviceController by inner {
            override suspend fun awaitScreenChange(since: Long, maxMs: Long) {
                delay(120L)
            }
        }
        val ex = ToolExecutor(dev, FakeUserGate())
        val start = testScheduler.currentTime
        val res = ex.execute(call("tap", """{"index":1}"""), TreeCompressor.compress(before))

        assertEquals(120L, testScheduler.currentTime - start)
        assertTrue(inner.calls.contains("click(Submit)"))
        assertTrue(inner.calls.none { it.startsWith("tap(") })
        assertTrue(res.output, res.output.startsWith("OK\n\n# Screen\n"))
    }

    @Test fun batchClickFallbackUses400msProbeAndLiveBoundsAndReportsFallback() = runTest {
        val btn = button("Next", Bounds(100, 200, 300, 280))
        val page = snap(btn)
        val dev = FakeDeviceController(listOf(page)).apply {
            clickWorks = true
            liveBoundsHook = { Bounds(140, 260, 340, 340) }
        }
        val ex = ToolExecutor(dev, FakeUserGate())
        val res = ex.execute(
            call("batch", """{"actions":[{"tool":"tap","args":{"index":1}}]}"""),
            TreeCompressor.compress(page),
        )
        assertTrue(res.output, res.output.startsWith("1. tap: OK (touch fallback)"))
        assertEquals(1, dev.calls.count { it == "click(Next)" })
        assertEquals(1, dev.calls.count { it == "tap(240,300)" })
    }

    @Test fun confirmedMoneySecurityDeleteNeverDoubleTapAfterClick() = runTest {
        for (risk in listOf("money", "security", "delete")) {
            val page = snap(button("Confirm", Bounds(100, 200, 300, 280)))
            val dev = FakeDeviceController(listOf(page)).apply { clickWorks = true }
            val gate = FakeUserGate().apply { confirmResult = true }
            val ex = ToolExecutor(dev, gate)
            val res = ex.execute(
                call("tap", """{"index":1,"risk":"$risk","user_authorized":false}"""),
                TreeCompressor.compress(page),
            )
            assertTrue("$risk: ${res.output}", res.output.startsWith("OK"))
            assertEquals(1, gate.confirms.size)
            assertEquals(1, dev.calls.count { it == "click(Confirm)" })
            assertTrue("$risk must never fallback tap", dev.calls.none { it.startsWith("tap(") })
        }
    }

    @Test fun userAuthorizedSendAndDeleteNeverDoubleTapAfterClick() = runTest {
        val cases = listOf(
            "Send" to """{"index":1,"risk":"send","user_authorized":true}""",
            "Delete" to """{"index":1,"risk":"delete","delete_scope":"one","user_authorized":true}""",
            "Save" to """{"index":1,"risk":"change","user_authorized":true}""",
        )
        for ((label, args) in cases) {
            val page = snap(button(label, Bounds(100, 200, 300, 280)))
            val dev = FakeDeviceController(listOf(page)).apply { clickWorks = true }
            val gate = FakeUserGate()
            val ex = ToolExecutor(dev, gate).apply { userSaid("Please $label this item") }
            val res = ex.execute(call("tap", args), TreeCompressor.compress(page))
            assertTrue("$label: ${res.output}", res.output.startsWith("OK"))
            assertTrue("$label should pass without confirmation card", gate.confirms.isEmpty())
            assertEquals(1, dev.calls.count { it == "click($label)" })
            assertTrue("$label must never fallback tap", dev.calls.none { it.startsWith("tap(") })
        }
    }

    @Test fun partiallyCoveredNodePreservesUncoveredBoundsAcrossLiveTap() = runTest {
        val halfCovered = button("List", Bounds(100, 1000, 900, 1400)).copy(
            uncovered = Bounds(100, 1000, 900, 1200),
        )
        // Unchanged live bounds keep uncovered center (500, 1100), not full bounds center (500, 1200).
        val unchangedDev = FakeDeviceController(listOf(snap(halfCovered))).apply { clickWorks = false }
        ToolExecutor(unchangedDev, FakeUserGate()).execute(
            call("tap", """{"index":1}"""),
            TreeCompressor.compress(snap(halfCovered)),
        )
        assertTrue(unchangedDev.calls.toString(), unchangedDev.calls.contains("tap(500,1100)"))

        // Slightly shifted live bounds intersecting uncovered stay clipped inside uncovered: (100, 1020, 900, 1200) -> (500, 1110).
        val shiftedDev = FakeDeviceController(listOf(snap(halfCovered))).apply {
            clickWorks = false
            liveBoundsHook = { Bounds(100, 1020, 900, 1420) }
        }
        ToolExecutor(shiftedDev, FakeUserGate()).execute(
            call("tap", """{"index":1}"""),
            TreeCompressor.compress(snap(halfCovered)),
        )
        assertTrue(shiftedDev.calls.toString(), shiftedDev.calls.contains("tap(500,1110)"))
    }

    @Test fun nodeMatchUniqueMovedHandlesMovedPathAndRejectsResizedOrAnonymous() {
        val target = button("Checkout", Bounds(100, 1200, 900, 1300), viewId = "com.shop:id/checkout")

        // Moved far down with path change, same class, same size (within slack), matching id & text.
        assertTrue(
            NodeMatch.uniqueMoved(
                target,
                "android.widget.Button",
                "com.shop:id/checkout",
                "Checkout",
                null,
                Bounds(100, 1650, 904, 1752),
            ),
        )

        // Different text or class or resized > SIZE_SLACK must be rejected.
        assertFalse(
            NodeMatch.uniqueMoved(
                target,
                "android.widget.Button",
                "com.shop:id/checkout",
                "Delete",
                null,
                Bounds(100, 1650, 900, 1750),
            ),
        )
        assertFalse(
            NodeMatch.uniqueMoved(
                target,
                "android.widget.TextView",
                "com.shop:id/checkout",
                "Checkout",
                null,
                Bounds(100, 1650, 900, 1750),
            ),
        )
        assertFalse(
            NodeMatch.uniqueMoved(
                target,
                "android.widget.Button",
                "com.shop:id/checkout",
                "Checkout",
                null,
                Bounds(100, 1650, 950, 1750),
            ),
        )

        // Anonymous node (blank/null viewId, text, desc) must never match by uniqueMoved.
        val anonymous = target.copy(text = "   ", viewId = null, contentDescription = null)
        assertFalse(
            NodeMatch.uniqueMoved(
                anonymous,
                "android.widget.Button",
                null,
                "   ",
                null,
                Bounds(100, 1650, 900, 1750),
            ),
        )
    }

    @Test fun agentPromptPrefersSetOfMarkIndexAndKeepsCoordinateFallback() {
        val pixels = AgentPrompt.instructions(CoordinateFormat.IMAGE_PIXELS, images = true)
        assertFalse("This is the normal way to act" in pixels)
        assertTrue("Set-of-Mark" in pixels)
        assertTrue("Prefer index" in pixels)
        assertTrue("tap that point with x and y" in pixels)
        assertTrue("pixels of the latest screenshot" in pixels)
        assertTrue(VisionProfile.UNSCALED.format == CoordinateFormat.IMAGE_PIXELS)
    }
}
