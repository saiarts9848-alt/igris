package com.phoneuse.agent

import com.phoneuse.screen.ScreenBusy
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.delay

/**
 * Deterministic, zero-LLM-call in-app search:
 * 1) Ensures the target app is in front (skips relaunch if already active).
 * 2) Finds an already-open search input OR clicks the app's search icon/bar and waits briefly for the editor.
 * 3) Types the query via fast [DeviceController.setText] and submits via [DeviceController.imeEnter] (or a
 *    visible search/submit button fallback for API 29 / custom search bars).
 */
internal object FastAppSearch {
    private const val APP_WAIT_MS = 1600L
    private const val APP_POLL_MS = 60L
    private const val EDITOR_WAIT_MS = 750L
    private const val EDITOR_POLL_MS = 50L

    private val SEARCH_WORDS = listOf("search", "find", "query", "filter", "검색", "찾기")
    private val SUBMIT_WORDS = listOf("search", "go", "submit", "done", "검색")

    suspend fun searchInApp(
        device: DeviceController,
        packageName: String,
        query: String,
    ): Boolean {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return false

        var snap = runCatching { device.preview(emptyList()) }.getOrNull()
        if (snap == null || snap.packageName != packageName || ScreenBusy.isBlank(snap)) {
            if (!device.launchApp(packageName, fresh = false)) return false
            snap = awaitPackage(device, packageName, APP_WAIT_MS) ?: return false
        }

        var editor = findSearchEditor(snap)
        if (editor == null) {
            val trigger = findSearchTrigger(snap) ?: return false
            val pt = trigger.uncovered ?: trigger.bounds
            val clicked = device.click(trigger) || (!pt.isEmpty && device.tap(pt.centerX, pt.centerY))
            if (!clicked) return false
            editor = awaitSearchEditor(device, packageName, EDITOR_WAIT_MS) ?: return false
        }

        if (!device.setText(editor, cleanQuery)) return false
        if (!device.imeEnter(editor)) {
            val after = runCatching { device.preview(emptyList()) }.getOrNull()
            val submit = after?.let { findSubmitButton(it, editor) }
            if (submit != null) {
                val pt = submit.uncovered ?: submit.bounds
                device.click(submit) || (!pt.isEmpty && device.tap(pt.centerX, pt.centerY))
            }
        }
        return true
    }

    private suspend fun awaitPackage(
        device: DeviceController,
        packageName: String,
        maxMs: Long,
    ): ScreenSnapshot? {
        var elapsed = 0L
        while (elapsed <= maxMs) {
            val snap = runCatching { device.preview(emptyList()) }.getOrNull()
            if (snap != null && !snap.truncated && snap.packageName == packageName && !ScreenBusy.isBlank(snap)) {
                return snap
            }
            if (elapsed >= maxMs) break
            val step = minOf(APP_POLL_MS, maxMs - elapsed)
            delay(step)
            elapsed += step
        }
        return null
    }

    private suspend fun awaitSearchEditor(
        device: DeviceController,
        packageName: String,
        maxMs: Long,
    ): UiNode? {
        var elapsed = 0L
        while (elapsed <= maxMs) {
            val snap = runCatching { device.preview(emptyList()) }.getOrNull()
            if (snap != null && snap.packageName == packageName) {
                findSearchEditor(snap)?.let { return it }
            }
            if (elapsed >= maxMs) break
            val step = minOf(EDITOR_POLL_MS, maxMs - elapsed)
            delay(step)
            elapsed += step
        }
        return null
    }

    internal fun findSearchEditor(snap: ScreenSnapshot): UiNode? {
        val nodes = flatten(snap.appRoots)
        val editables = nodes.filter { n ->
            n.editable && n.enabled && n.visibleToUser && !n.covered && !n.password && !n.bounds.isEmpty
        }
        if (editables.isEmpty()) return null

        val halfY = (snap.displayHeight.takeIf { it > 0 } ?: 1920) / 2
        var best: UiNode? = null
        var bestScore = Int.MIN_VALUE
        for (n in editables) {
            var score = 0
            if (n.focused) score += 100
            val id = n.viewId?.lowercase().orEmpty()
            val cls = n.className?.lowercase().orEmpty()
            val label = listOfNotNull(n.hint, n.contentDescription, n.text).joinToString(" ").lowercase()
            if (SEARCH_WORDS.any { it in id }) score += 60
            if (SEARCH_WORDS.any { it in label }) score += 50
            if ("search" in cls) score += 40
            if (n.bounds.centerY <= halfY) score += 15
            if (score > bestScore) {
                bestScore = score
                best = n
            }
        }
        // If there is only a single editable field on screen, allow it even without "search" in its id/hint.
        return if (bestScore >= 40 || editables.size == 1) best else null
    }

    internal fun findSearchTrigger(snap: ScreenSnapshot): UiNode? {
        val nodes = flatten(snap.appRoots)
        val topBandY = ((snap.displayHeight.takeIf { it > 0 } ?: 1920) * 0.40).toInt()
        var best: UiNode? = null
        var bestScore = 0
        for (n in nodes) {
            if (!n.enabled || !n.visibleToUser || n.covered || n.password || n.bounds.isEmpty) continue
            val id = n.viewId?.lowercase().orEmpty()
            val cls = n.className?.lowercase().orEmpty()
            val hintOrDesc = listOfNotNull(n.hint, n.contentDescription).joinToString(" ").lowercase()
            val text = n.text?.lowercase().orEmpty()
            if (text.length > 40) continue

            var score = 0
            if (SEARCH_WORDS.any { it in id }) score += 70
            if (SEARCH_WORDS.any { it in hintOrDesc }) score += 60
            if (SEARCH_WORDS.any { text == it || text.startsWith("$it ") || text.endsWith(" $it") }) score += 45
            if ("searchview" in cls) score += 50
            if (score == 0) continue

            if (n.clickable || n.editable) score += 20
            if (n.bounds.centerY <= topBandY) score += 15
            if (score > bestScore) {
                bestScore = score
                best = n
            }
        }
        return if (bestScore >= 60) best else null
    }

    private fun findSubmitButton(snap: ScreenSnapshot, editor: UiNode): UiNode? {
        val nodes = flatten(snap.appRoots)
        return nodes.firstOrNull { n ->
            n !== editor &&
                n.clickable &&
                n.enabled &&
                n.visibleToUser &&
                !n.covered &&
                !n.bounds.isEmpty &&
                run {
                    val id = n.viewId?.lowercase().orEmpty()
                    val label = listOfNotNull(n.contentDescription, n.text).joinToString(" ").lowercase().trim()
                    SUBMIT_WORDS.any { w -> w in id || label == w }
                }
        }
    }

    private fun flatten(roots: List<UiNode>): List<UiNode> {
        val out = ArrayList<UiNode>(64)
        fun visit(node: UiNode) {
            out.add(node)
            for (c in node.children) visit(c)
        }
        for (r in roots) visit(r)
        return out
    }
}
