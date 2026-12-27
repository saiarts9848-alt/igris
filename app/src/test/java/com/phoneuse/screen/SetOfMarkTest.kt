package com.phoneuse.screen

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SetOfMarkTest {
    private fun node(
        label: String,
        bounds: Bounds,
        clickable: Boolean = true,
        visibleToUser: Boolean = true,
        covered: Boolean = false,
        uncovered: Bounds? = null,
    ) = UiNode(
        windowId = 0,
        path = listOf(bounds.left, bounds.top),
        className = "android.widget.Button",
        text = label,
        contentDescription = null,
        hint = null,
        viewId = null,
        bounds = bounds,
        clickable = clickable,
        visibleToUser = visibleToUser,
        covered = covered,
        uncovered = uncovered,
    )

    @Test fun projectsAndScalesVisibleElementsMatchingIndices() {
        val snap = ScreenSnapshot(
            "com.app",
            1080,
            2400,
            listOf(
                node("First", Bounds(100, 200, 500, 400)),
                node("Second", Bounds(200, 600, 880, 1000)),
            ),
        )
        val compressed = TreeCompressor.compress(snap)
        val boxes = SetOfMark.boxes(compressed, ImageSize(540, 1200))

        assertEquals(
            listOf(
                MarkBox(index = 1, left = 50, top = 100, right = 250, bottom = 200),
                MarkBox(index = 2, left = 100, top = 300, right = 440, bottom = 500),
            ),
            boxes,
        )
    }

    @Test fun usesUncoveredBoundsAndClipsPartiallyOffscreenElements() {
        val partial = node("Partial", Bounds(-100, 2200, 400, 2600))
        val occluded = node(
            "HalfCovered",
            Bounds(100, 1000, 900, 1400),
            uncovered = Bounds(100, 1000, 900, 1200),
        )
        val compressed = TreeCompressor.compress(
            ScreenSnapshot("com.app", 1080, 2400, listOf(partial, occluded)),
        )

        val boxes = SetOfMark.boxes(compressed, ImageSize(540, 1200))
        assertEquals(
            listOf(
                MarkBox(index = 1, left = 0, top = 1100, right = 200, bottom = 1200),
                MarkBox(index = 2, left = 50, top = 500, right = 450, bottom = 600),
            ),
            boxes,
        )
    }

    @Test fun filtersInvisibleCoveredEmptyAndOffscreenElementsWithoutShiftingIndices() {
        val hidden = node("Hidden", Bounds(100, 100, 300, 200), visibleToUser = false)
        val covered = node("Covered", Bounds(100, 300, 300, 400), covered = true)
        val empty = node("Empty", Bounds(100, 500, 100, 600))
        val offscreen = node("Offscreen", Bounds(1200, 100, 1400, 200))
        val visible = node("Visible", Bounds(100, 700, 500, 900))
        val compressed = TreeCompressor.compress(
            ScreenSnapshot("com.app", 1080, 2400, listOf(hidden, covered, empty, offscreen, visible)),
        )

        // TreeCompressor includes `hidden` (visibleToUser=false, non-covered, in-bounds) as [1] and `visible` as [2],
        // and SetOfMark keeps [2] for `visible` while filtering `hidden` out.
        val expectedIndex = compressed.elements.entries.single { it.value.text == "Visible" }.key
        val boxes = SetOfMark.boxes(compressed, ImageSize(540, 1200))
        assertEquals(listOf(MarkBox(expectedIndex, 50, 350, 250, 450)), boxes)
    }

    @Test fun returnsEmptyForBlockedOrInvalidSizes() {
        val compressed = TreeCompressor.compress(
            ScreenSnapshot("com.app", 1080, 2400, listOf(node("Ok", Bounds(10, 10, 100, 100)))),
        )
        val blocked = CompressedScreen(
            compressed.text, compressed.elements, compressed.labels, compressed.packageName,
            compressed.fullLabels, compressed.displayWidth, compressed.displayHeight, captureBlocked = true,
        )
        assertTrue(SetOfMark.boxes(blocked, ImageSize(540, 1200)).isEmpty())
        assertTrue(SetOfMark.boxes(compressed, ImageSize(0, 1200)).isEmpty())
        assertTrue(SetOfMark.boxes(compressed, ImageSize(540, 0)).isEmpty())
    }
}
