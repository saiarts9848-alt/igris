package com.phoneuse.live

import com.phoneuse.agent.*
import com.phoneuse.i18n.tr
import com.phoneuse.model.InputItem
import com.phoneuse.risk.RiskCategory
import com.phoneuse.screen.ImageLimits
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import com.phoneuse.service.AccessibilityTreeReader
import com.phoneuse.skydive.InputVisual
import com.phoneuse.skydive.control.ScreenPoint
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

internal data class Pixel(val x: Int, val y: Int)
internal data class Proposal(
    val label: String,
    val start: Pixel?,
    val end: Pixel? = null,
    val decision: CompletableDeferred<Boolean> = CompletableDeferred(),
)

internal class LivePanel(val control: Boolean) {
    val mic = MutableStateFlow(true)
    val editing = MutableStateFlow(false)
    val instructions = Channel<String>(1)
    val status = MutableStateFlow(tr("Connecting…", "연결 중…"))
    val proposal = MutableStateFlow<Proposal?>(null)
    val pointer = MutableStateFlow<Pixel?>(null)
}

private val SCROLL_DIRECTIONS = setOf("up", "down", "left", "right")

internal data class LiveStep(val request: InputItem.FunctionCall?, val preview: Proposal, val risk: String = "none")

/** Rebuild every argument locally. No user_authorized, submit, URIs, batches or arbitrary tool names. */
internal fun LiveCall.validate(control: Boolean, width: Int, height: Int): LiveStep? {
    if (width <= 0 || height <= 0 || (!control && name != "point")) return null
    fun axis(key: String, size: Int): Int? {
        val v = (args[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: return null
        return if (v in 0..1000) (v / 1000.0 * (size - 1)).roundToInt() else null
    }
    fun point(suffix: String): Pixel? {
        val x = axis("x$suffix", width) ?: return null
        val y = axis("y$suffix", height) ?: return null
        return Pixel(x, y)
    }
    // The Live model judges each action's risk, as the agent does. An approval of the proposal never stands in for
    // a declared risk: the executor's card for it is refused (see LiveScreen.perform).
    val risk = (args["risk"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase() ?: "none"
    if (risk !in LIVE_RISKS) return null
    fun call(tool: String, body: JsonObjectBuilder.() -> Unit) =
        InputItem.FunctionCall(id, tool, buildJsonObject { body(); put("risk", risk) }.toString())
    return when (name) {
        "point", "tap", "type", "type_text" -> {
            val p = point("") ?: return null
            if (name == "point") return LiveStep(null, Proposal("", p), risk)
            val isType = name == "type" || name == "type_text"
            val text = if (isType) {
                (args["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.takeIf { it.isNotBlank() && it.length <= 120 && it.none(Char::isISOControl) } ?: return null
            } else null
            val tool = if (isType) "type_text" else "tap"
            val label = if (text == null) tr("Tap the marked spot?", "표시한 곳을 누를까요?")
            else tr("Replace field with “$text”?", "입력란을 ‘$text’로 바꿀까요?")
            LiveStep(call(tool) { put("x", p.x); put("y", p.y); text?.let { put("text", it) } }, Proposal(label, p), risk)
        }
        "scroll" -> {
            val dir = (args["direction"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.lowercase()
                ?.takeIf { it in SCROLL_DIRECTIONS } ?: return null
            val p = if ("x" in args || "y" in args) (point("") ?: return null) else null
            val label = when (dir) {
                "up" -> tr("Scroll up?", "위로 스크롤할까요?")
                "down" -> tr("Scroll down?", "아래로 스크롤할까요?")
                "left" -> tr("Scroll left?", "왼쪽으로 스크롤할까요?")
                else -> tr("Scroll right?", "오른쪽으로 스크롤할까요?")
            }
            LiveStep(call("scroll") { put("direction", dir) }, Proposal(label, p), risk)
        }
        "swipe" -> {
            val a = point("1") ?: return null
            val b = point("2") ?: return null
            LiveStep(
                call("swipe") { put("x1", a.x); put("y1", a.y); put("x2", b.x); put("y2", b.y) },
                Proposal(tr("Swipe along the arrow?", "화살표 방향으로 밀까요?"), a, b),
                risk,
            )
        }
        "back" -> LiveStep(call("press_key") { put("key", "back") }, Proposal(tr("Go back?", "뒤로 갈까요?"), null), risk)
        "home" -> LiveStep(call("press_key") { put("key", "home") }, Proposal(tr("Go home?", "홈으로 갈까요?"), null), risk)
        "open_app" -> {
            val appName = (args["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
                ?.takeIf { it.isNotEmpty() && it.length <= 80 && it.none(Char::isISOControl) } ?: return null
            LiveStep(
                call("open_app") { put("name", appName) },
                Proposal(tr("Open $appName?", "$appName 앱을 열까요?"), null),
                risk,
            )
        }
        else -> null
    }
}

internal class LiveScreen(
    private val device: DeviceController,
    private val panel: LivePanel,
    private val unlocked: () -> Boolean,
    private val covered: suspend (Pixel) -> Boolean,
    private val confirmEachStep: Boolean = true,
    private val riskGate: UserGate = MANUAL_GATE,
    private val onTapVisual: (InputVisual) -> Unit = {},
    private val onSyntheticTouch: () -> Unit = {},
) {
    // The risk check can itself suspend for another capture. Recheck at the dispatch boundary too.
    @Volatile private var approved: ScreenSnapshot? = null
    private val guarded = object : DeviceController by device {
        private suspend fun stillApproved(): Boolean {
            val expected = approved ?: return false
            val fresh = device.confirmationSnapshot()
            currentCoroutineContext().ensureActive()
            return shareable(fresh) && expected == fresh
        }

        override suspend fun tap(x: Int, y: Int): Boolean {
            if (covered(Pixel(x, y)) || !stillApproved()) return false
            onSyntheticTouch()
            onTapVisual(InputVisual.Tap(ScreenPoint(x, y)))
            return device.tap(x, y)
        }

        override suspend fun setText(node: UiNode, text: String): Boolean {
            if (!stillApproved()) return false
            onSyntheticTouch()
            return device.setText(node, text)
        }

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
            if (covered(Pixel(x1, y1)) || !stillApproved()) return false
            onSyntheticTouch()
            onTapVisual(InputVisual.Swipe(ScreenPoint(x1, y1), ScreenPoint(x2, y2), durationMs.toInt()))
            return device.swipe(x1, y1, x2, y2, durationMs)
        }

        override suspend fun scroll(node: UiNode?, direction: String): Boolean {
            if (!stillApproved()) return false
            onSyntheticTouch()
            return device.scroll(node, direction)
        }

        override suspend fun globalAction(action: GlobalAction): Boolean {
            if ((action != GlobalAction.BACK && action != GlobalAction.HOME) || !device.canCaptureScreen() || !stillApproved()) {
                return false
            }
            onSyntheticTouch()
            return device.globalAction(action)
        }

        override suspend fun launchApp(packageName: String, fresh: Boolean): Boolean {
            if (!unlocked() || panel.editing.value || packageName == AccessibilityTreeReader.OWN_PACKAGE) return false
            if (approved != null && !stillApproved()) return false
            onSyntheticTouch()
            return device.launchApp(packageName, fresh)
        }
    }
    private val executor = ToolExecutor(guarded, riskGate, trustUserAuthorized = false, visionOnly = true)

    @Volatile private var last: ScreenSnapshot? = null
    private val actionEpoch = AtomicLong(0L)
    private val captureMutex = Mutex()
    private val actionMutex = Mutex()

    private fun privateNode(node: UiNode): Boolean =
        node.password || (node.editable && executor.protectedField(node)) || node.children.any(::privateNode)

    private fun shareable(s: ScreenSnapshot) = unlocked() && !panel.editing.value && !s.ownAppInFront && !s.ownAppVisible && !s.activeIsSystem &&
        !s.packageName.isNullOrBlank() && s.appRoots.isNotEmpty() && !s.truncated && s.roots.none(::privateNode)

    suspend fun frame(send: (ByteArray) -> Unit) = captureMutex.withLock {
        val epochBefore = actionEpoch.get()
        val before = device.confirmationSnapshot()
        val jpeg = if (shareable(before)) device.screenshot(LIVE_LIMITS)?.jpeg else null
        currentCoroutineContext().ensureActive()
        if (jpeg == null) {
            if (actionEpoch.get() == epochBefore) {
                last = null
                panel.pointer.value = null
            }
            panel.status.value = if (before.ownAppInFront) tr("Open another app", "다른 앱을 열어 주세요")
            else tr("Screen paused", "화면 공유 대기")
        } else {
            send(jpeg)
            if (actionEpoch.get() == epochBefore) {
                if (last != before) panel.pointer.value = null
                last = before
            }
            panel.status.value = when {
                !panel.control -> tr("Sharing · guide", "공유 중 · 안내")
                confirmEachStep -> tr("Sharing · ask to act", "공유 중 · 승인 후 조작")
                else -> tr("Sharing · live", "공유 중 · 실시간")
            }
        }
    }

    suspend fun perform(call: LiveCall): String = actionMutex.withLock {
        val stale = "Screen unavailable or changed. Wait for a fresh frame."
        val screen = last
        if (screen == null && call.name != "open_app") return stale
        val width = screen?.displayWidth ?: 1
        val height = screen?.displayHeight ?: 1
        val step = call.validate(panel.control, width, height) ?: return "Invalid request."
        val prompt = step.preview
        val points = listOfNotNull(prompt.start, prompt.end)
        if (points.any { covered(it) }) return "Live dock covers the target. Ask user to move it."
        if (screen != null) {
            if (device.confirmationSnapshot() != screen || !shareable(screen)) return stale
        } else {
            if (!unlocked() || panel.editing.value) return stale
        }
        if (step.request == null) {
            actionEpoch.incrementAndGet()
            panel.pointer.value = prompt.start
            return "Highlighted only."
        }
        actionEpoch.incrementAndGet()
        last = null
        panel.pointer.value = null
        if (confirmEachStep) {
            panel.proposal.value = prompt
            try {
                if (withTimeoutOrNull(15_000) { prompt.decision.await() } != true) return "Declined. Do not retry."
                if (points.any { covered(it) }) return stale
                if (screen != null) {
                    if (device.confirmationSnapshot() != screen || !shareable(screen)) return stale
                } else if (!unlocked() || panel.editing.value) {
                    return stale
                }
            } finally {
                panel.proposal.value = null
            }
        }
        if (step.risk != "none" && step.request.name !in RiskDeclaration.JUDGED_TOOLS) {
            val category = RiskCategory.entries.firstOrNull { it.name.lowercase() == step.risk }
            if (category != null && !riskGate.confirm(category, prompt.label)) {
                return "Blocked or unverified. Do not retry. Leave this step to the user."
            }
        }
        currentCoroutineContext().ensureActive()
        approved = screen
        val result = try {
            executor.execute(step.request, screen?.let(TreeCompressor::compress))
        } finally {
            approved = null
        }
        when (result.fact) {
            is ActionFact.Dispatched, is ActionFact.Checked, ActionFact.AppVisible -> "Dispatched. Verify on the next frame."
            else -> "Blocked or unverified. Do not retry. Leave this step to the user."
        }
    }

    companion object {
        val LIVE_LIMITS = ImageLimits(maxEdge = 1280)
        val MANUAL_GATE = object : UserGate {
            override suspend fun confirm(category: RiskCategory, summary: String) = false
            override suspend fun ask(question: String, options: List<String>) = error("Manual action required")
            override suspend fun handToUser(reason: String) = error("Manual action required")
        }
    }
}
