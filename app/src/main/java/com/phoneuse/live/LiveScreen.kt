package com.phoneuse.live

import com.phoneuse.agent.*
import com.phoneuse.i18n.tr
import com.phoneuse.model.InputItem
import com.phoneuse.risk.RiskCategory
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.TreeCompressor
import com.phoneuse.screen.UiNode
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import kotlin.math.roundToInt

internal data class Pixel(val x: Int, val y: Int)
internal data class Proposal(
    val label: String, val start: Pixel?, val end: Pixel? = null,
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

internal data class LiveStep(val request: InputItem.FunctionCall?, val preview: Proposal)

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
        "point", "tap", "type_text" -> {
            val p = point("") ?: return null
            if (name == "point") return LiveStep(null, Proposal("", p))
            val text = if (name == "type_text") {
                (args["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?.takeIf { it.isNotBlank() && it.length <= 120 && it.none(Char::isISOControl) } ?: return null
            } else null
            val label = if (text == null) tr("Tap the marked spot?", "표시한 곳을 누를까요?")
                else tr("Replace field with “$text”?", "입력란을 ‘$text’로 바꿀까요?")
            LiveStep(call(name) { put("x", p.x); put("y", p.y); text?.let { put("text", it) } }, Proposal(label, p))
        }
        "swipe" -> {
            val a = point("1") ?: return null
            val b = point("2") ?: return null
            LiveStep(call(name) {
                put("x1", a.x); put("y1", a.y); put("x2", b.x); put("y2", b.y)
            }, Proposal(tr("Swipe along the arrow?", "화살표 방향으로 밀까요?"), a, b))
        }
        "back" -> LiveStep(call("press_key") { put("key", "back") }, Proposal(tr("Go back?", "뒤로 갈까요?"), null))
        else -> null
    }
}

internal class LiveScreen(
    private val device: DeviceController,
    private val panel: LivePanel,
    private val unlocked: () -> Boolean,
    private val covered: suspend (Pixel) -> Boolean,
) {
    // A normal per-action approval is never a substitute for the agent's risk checks.
    private val manual = object : UserGate {
        override suspend fun confirm(category: RiskCategory, summary: String) = false
        override suspend fun ask(question: String, options: List<String>) = error("Manual action required")
        override suspend fun handToUser(reason: String) = error("Manual action required")
    }
    // The risk check can itself suspend for another capture. Recheck at the dispatch boundary too.
    private var approved: ScreenSnapshot? = null
    private val guarded = object : DeviceController by device {
        private suspend fun stillApproved(): Boolean {
            val expected = approved ?: return false
            val fresh = device.confirmationSnapshot()
            currentCoroutineContext().ensureActive()
            return shareable(fresh) && expected == fresh
        }

        override suspend fun tap(x: Int, y: Int) =
            !covered(Pixel(x, y)) && stillApproved() && device.tap(x, y)

        override suspend fun setText(node: UiNode, text: String) =
            stillApproved() && device.setText(node, text)

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long) =
            !covered(Pixel(x1, y1)) && stillApproved() && device.swipe(x1, y1, x2, y2, durationMs)

        override suspend fun globalAction(action: GlobalAction) =
            action == GlobalAction.BACK && device.canCaptureScreen() && stillApproved() && device.globalAction(action)
    }
    private val executor = ToolExecutor(guarded, manual, trustUserAuthorized = false, visionOnly = true)
    private var last: ScreenSnapshot? = null
    private val lock = Mutex()

    private fun privateNode(node: UiNode): Boolean =
        node.password || (node.editable && executor.protectedField(node)) || node.children.any(::privateNode)

    private fun shareable(s: ScreenSnapshot) = unlocked() && !panel.editing.value && !s.ownAppInFront && !s.ownAppVisible && !s.activeIsSystem &&
        !s.packageName.isNullOrBlank() && s.appRoots.isNotEmpty() && !s.truncated && s.roots.none(::privateNode)

    suspend fun frame(send: (ByteArray) -> Unit) = lock.withLock {
        val before = device.confirmationSnapshot()
        val jpeg = if (shareable(before)) device.screenshot()?.jpeg else null
        currentCoroutineContext().ensureActive()
        if (jpeg == null) {
            last = null
            panel.pointer.value = null
            panel.status.value = if (before.ownAppInFront) tr("Open another app", "다른 앱을 열어 주세요")
                else tr("Screen paused", "화면 공유 대기")
        } else {
            send(jpeg)
            if (last != before) panel.pointer.value = null
            last = before
            panel.status.value = if (panel.control) tr("Sharing · ask to act", "공유 중 · 승인 후 조작")
                else tr("Sharing · guide", "공유 중 · 안내")
        }
    }

    suspend fun perform(call: LiveCall): String = lock.withLock {
        val stale = "Screen unavailable or changed. Wait for a fresh frame."
        val screen = last ?: return stale
        val step = call.validate(panel.control, screen.displayWidth, screen.displayHeight) ?: return "Invalid request."
        val prompt = step.preview
        val points = listOfNotNull(prompt.start, prompt.end)
        if (points.any { covered(it) }) return "Live dock covers the target. Ask user to move it."
        if (device.confirmationSnapshot() != screen || !shareable(screen)) return stale
        if (step.request == null) {
            panel.pointer.value = prompt.start
            return "Highlighted only."
        }
        last = null
        panel.pointer.value = null
        panel.proposal.value = prompt
        try {
            if (withTimeoutOrNull(15_000) { prompt.decision.await() } != true) return "Declined. Do not retry."
            if (points.any { covered(it) } || device.confirmationSnapshot() != screen || !shareable(screen)) return stale
        } finally {
            panel.proposal.value = null
        }
        currentCoroutineContext().ensureActive()
        approved = screen
        val result = try {
            executor.execute(step.request, TreeCompressor.compress(screen))
        } finally {
            approved = null
        }
        when (result.fact) {
            is ActionFact.Dispatched, is ActionFact.Checked -> "Dispatched. Verify on the next frame."
            else -> "Blocked or unverified. Do not retry. Leave this step to the user."
        }
    }
}
