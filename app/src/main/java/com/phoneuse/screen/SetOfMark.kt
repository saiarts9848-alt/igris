package com.phoneuse.screen

import kotlin.math.roundToInt

/** A bounding box in screenshot pixel coordinates for Set-of-Mark annotation, matching `[index]` in the element list. */
data class MarkBox(
    val index: Int,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
)

/**
 * Pure-JVM Set-of-Mark box computation: projects visible, uncovered elements from [CompressedScreen.elements]
 * into screenshot pixel space [ImageSize], preserving exact `[n]` indices.
 */
object SetOfMark {
    fun boxes(screen: CompressedScreen, imageSize: ImageSize): List<MarkBox> {
        if (screen.captureBlocked) return emptyList()
        if (screen.displayWidth <= 0 || screen.displayHeight <= 0) return emptyList()
        if (imageSize.width <= 0 || imageSize.height <= 0) return emptyList()
        if (screen.elements.isEmpty()) return emptyList()

        val dw = screen.displayWidth
        val dh = screen.displayHeight
        val iw = imageSize.width
        val ih = imageSize.height
        val out = ArrayList<MarkBox>(screen.elements.size)

        for ((index, node) in screen.elements) {
            if (!node.visibleToUser || node.covered) continue
            val raw = node.uncovered ?: node.bounds
            if (raw.isEmpty) continue

            val cl = maxOf(raw.left, 0)
            val ct = maxOf(raw.top, 0)
            val cr = minOf(raw.right, dw)
            val cb = minOf(raw.bottom, dh)
            if (cr <= cl || cb <= ct) continue

            val l = (cl.toDouble() * iw / dw).roundToInt().coerceIn(0, iw - 1)
            val t = (ct.toDouble() * ih / dh).roundToInt().coerceIn(0, ih - 1)
            val r = (cr.toDouble() * iw / dw).roundToInt().coerceIn(0, iw)
            val b = (cb.toDouble() * ih / dh).roundToInt().coerceIn(0, ih)
            if (r <= l || b <= t) continue

            out += MarkBox(index, l, t, r, b)
        }
        return out
    }
}
