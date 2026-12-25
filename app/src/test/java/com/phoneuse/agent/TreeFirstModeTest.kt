package com.phoneuse.agent

import com.phoneuse.screen.Bounds
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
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

    @Test fun capturesScreenshotOnStoppedOrNoChange() {
        val screen = screenOf("Wi-Fi", "Bluetooth", "Display", "Battery")
        val ex = executor(treeFirst = true)
        assertFalse(ex.shouldSkipScreenshot("STOPPED: target missing", screen))
        assertFalse(ex.shouldSkipScreenshot("OK (no visible change)", screen))
    }

    @Test fun capturesScreenshotWhenDisabledOrVisionOnly() {
        val screen = screenOf("Wi-Fi", "Bluetooth", "Display", "Battery")
        assertFalse(executor(treeFirst = false).shouldSkipScreenshot("OK", screen))
        assertFalse(executor(treeFirst = true, visionOnly = true).shouldSkipScreenshot("OK", screen))
    }
}
