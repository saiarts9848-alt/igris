package com.phoneuse.agent

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TreeFirstModeTest {
    private fun button(text: String, y: Int) = UiNode(
        windowId = 0, path = listOf(y), className = "android.widget.Button", text = text,
        contentDescription = null, hint = null, viewId = null,
        bounds = Bounds(100, y, 300, y + 60), clickable = true, editable = false, password = false,
    )

    private fun screenOf(vararg labels: String) = TreeCompressor.compress(
        ScreenSnapshot("com.android.settings", 1080, 2400, labels.mapIndexed { i, l -> button(l, 100 + i * 100) }),
    )

    private fun executor(treeFirst: Boolean, visionOnly: Boolean = false) = ToolExecutor(
        device = FakeDeviceController(listOf(ScreenSnapshot("com.android.settings", 1080, 2400, emptyList()))),
        gate = FakeUserGate(),
        files = null,
        treeFirst = treeFirst,
        visionOnly = visionOnly,
    )

    @Test fun skipsScreenshotOnTextRichScreenWhenEnabled() {
        val screen = screenOf("Wi-Fi", "Bluetooth", "Display", "Battery")
        assertTrue(executor(treeFirst = true).shouldSkipScreenshot("OK", screen))
    }

    @Test fun capturesScreenshotOnSparseScreen() {
        val screen = screenOf("Play", "Mute")
        assertFalse(executor(treeFirst = true).shouldSkipScreenshot("OK", screen))
    }

    @Test fun capturesScreenshotOnStoppedOrSecondConsecutiveNoChange() {
        val screen = screenOf("Wi-Fi", "Bluetooth", "Display", "Battery")
        val ex = executor(treeFirst = true)
        assertFalse(ex.shouldSkipScreenshot("STOPPED: target missing", screen))
        // 1st "no visible change" on a text-rich treeFirst screen still skips screenshot.
        assertTrue(ex.shouldSkipScreenshot("OK (no visible change)", screen))
        // 2nd consecutive "no visible change" forces Capture.IMAGE.
        assertFalse(ex.shouldSkipScreenshot("OK (no visible change)", screen))
        // An "OK" screen change resets the consecutive counter.
        assertTrue(ex.shouldSkipScreenshot("OK", screen))
        assertTrue(ex.shouldSkipScreenshot("OK (no visible change)", screen))
    }

    @Test fun capturesScreenshotWhenDisabledOrVisionOnly() {
        val screen = screenOf("Wi-Fi", "Bluetooth", "Display", "Battery")
        assertFalse(executor(treeFirst = false).shouldSkipScreenshot("OK", screen))
        assertFalse(executor(treeFirst = true, visionOnly = true).shouldSkipScreenshot("OK", screen))
    }

    @Test fun deferredScreenshotRendersOnceAndDiscardsOnRetry() = kotlinx.coroutines.test.runTest {
        var renderedBoxes: List<com.phoneuse.screen.MarkBox>? = null
        var renderCount = 0
        var discardCount = 0
        val portrait = ScreenSnapshot(
            "com.android.settings", 1080, 2400,
            listOf(button("Wi-Fi", 100)),
        )
        val landscapeShot = Screenshot(
            size = com.phoneuse.screen.ImageSize(2400, 1080),
            render = { ByteArray(0) },
            discard = { discardCount++ },
        )
        val portraitShot = Screenshot(
            size = com.phoneuse.screen.ImageSize(540, 1200),
            render = { boxes ->
                renderCount++
                renderedBoxes = boxes
                byteArrayOf(1, 2, 3)
            },
            discard = { discardCount++ },
        )
        var shotCalls = 0
        val dev = object : DeviceController by FakeDeviceController(listOf(portrait)) {
            override suspend fun screenshot(limits: com.phoneuse.screen.ImageLimits): Screenshot {
                shotCalls++
                return if (shotCalls == 1) landscapeShot else portraitShot
            }
        }
        val ex = ToolExecutor(dev, FakeUserGate(), treeFirst = false)
        val result = ex.observe()
        assertEquals(1, renderCount)
        assertEquals(1, discardCount) // landscapeShot discarded on orientation mismatch retry
        assertTrue(renderedBoxes!!.isNotEmpty())
        org.junit.Assert.assertArrayEquals(byteArrayOf(1, 2, 3), result.screenshot)
    }
}
