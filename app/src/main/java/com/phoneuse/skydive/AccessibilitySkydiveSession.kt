package com.phoneuse.skydive

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.phoneuse.agent.GlobalAction
import com.phoneuse.i18n.tr
import com.phoneuse.overlay.OverlayUserGate
import com.phoneuse.risk.RiskCategory
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.skydive.control.PortalCommand
import com.phoneuse.skydive.control.ScreenPoint
import com.phoneuse.skydive.control.ScreenPrimitives
import com.phoneuse.skydive.bubble.SkydiveBubble
import com.phoneuse.skydive.overlay.SkydiveInkOverlay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import org.webrtc.YuvHelper
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.math.hypot

/**
 * A Skydive session on our accessibility service: screenshots go out as video, its commands come back as gestures.
 * Adapted from freefall's AndroidSkydiveSession (MIT), which uses Shizuku or Portal instead.
 *
 * [backgroundSince] is the wall-clock time our own app left the front, or null while it is in front: then nothing is
 * captured, heard or performed.
 */
internal class AccessibilitySkydiveSession(
    private val service: PhoneUseAccessibilityService,
    private val factory: ScreenWebRtcFactory,
    private val signaler: SkydiveSignaler,
    private val bar: SkydiveBubble,
    private val gate: OverlayUserGate,
    private val backgroundSince: StateFlow<Long?>,
    /** The microphone can be used; whether it is on is [voice]. */
    val hasMicrophone: Boolean,
    talk: Boolean,
) : SkydiveSession {
    private val controller = service.controller
    private val keyguard = checkNotNull(service.getSystemService(KeyguardManager::class.java))
    private val power = checkNotNull(service.getSystemService(PowerManager::class.java))

    /** The video as the session began: its size never changes. */
    private lateinit var original: SkydiveDisplay

    /** The screen in that video now ([SkydiveDisplay.fitting] once the phone has turned). */
    @Volatile private lateinit var display: SkydiveDisplay
    private lateinit var peer: SkydivePeer
    private var ink: SkydiveInkOverlay? = null

    @Volatile private var detail: ScreenDetail? = null

    @Volatile private var cursor: ScreenPoint? = null

    @Volatile private var frameFor: Long? = null

    @Volatile private var inputGeneration = 0L

    @Volatile private var sentGeneration = -1L

    private val talking = MutableStateFlow(talk && hasMicrophone)

    /** The user is being heard. Off, the microphone itself is off, not only silent. */
    val voice: Boolean get() = talking.value

    /** Whether the last captured frame shows the app under the bar instead of the bar. */
    @Volatile private var seesThroughBar = false

    override val backend = "accessibility"
    override val supportsPinch = true
    private val frameTimes = ArrayDeque<Long>()

    override val sentFrameMillis: List<Long> get() = synchronized(frameTimes) { frameTimes.toList() }

    override val currentDisplay get() = if (::display.isInitialized) display else null
    override val events get() = peer.events
    override val frameAfterInput get() = sentGeneration == inputGeneration
    override val visibleSinceMillis get() = backgroundSince.value?.takeIf { it == frameFor }
    override val overlayProblem get() = "OpenPhoneUse is open".takeIf { backgroundSince.value == null }

    @Volatile override var streamProblem: String? = null
        private set
    override val microphoneProblem: String?
        get() = when {
            !voice -> tr("Microphone off", "마이크 꺼짐")
            factory.screenMicrophoneFailed -> tr("Microphone unavailable", "마이크를 켜지 못했어요")
            else -> null
        }

    /** Returns whether it is on now. */
    fun setVoice(on: Boolean): Boolean {
        talking.value = on && hasMicrophone
        return voice
    }

    private fun checkScreen() {
        if (PhoneUseAccessibilityService.instance !== service) throw SkydiveFailure(tr("The accessibility service was turned off.", "접근성 서비스가 꺼졌어요."))
        if (keyguard.isKeyguardLocked || !power.isInteractive) throw SkydiveFailure(tr("The screen was locked, so the session ended.", "화면이 잠겨서 세션을 끝냈어요."))
    }

    override suspend fun connect(goal: String): SkydiveDisplay = withContext(Dispatchers.Default) {
        backgroundSince.filterNotNull().first()
        checkScreen()
        capture().use {
            original = it.display
            display = it.display
        }
        if (hasMicrophone) factory.useMicrophone(false)
        peer = SkydivePeer(if (hasMicrophone) factory.listeningScreenFactory else factory.screenFactory)
        peer.connect(signaler, goal, display, supportsPinch)
        display
    }

    override suspend fun stream(): Unit = withContext(Dispatchers.Default) {
        val video = Video(original)
        val pauses = launch(Dispatchers.Main.immediate) {
            backgroundSince.collect { background ->
                if (background == null) {
                    frameFor = null
                    closeInk()
                }
            }
        }
        val listening = launch {
            combine(talking, backgroundSince) { talk, background -> talk && background != null }.distinctUntilChanged().collect { on ->
                if (hasMicrophone) peer.restartRecording { factory.useMicrophone(on) }
                peer.listen(on)
            }
        }
        var sampleAt = 0L
        val startedAt = SystemClock.elapsedRealtime()
        try {
            while (isActive) {
                val background = backgroundSince.filterNotNull().first()
                val generation = inputGeneration
                val started = SystemClock.elapsedRealtime()
                checkScreen()
                capture().use {
                    currentCoroutineContext().ensureActive()
                    val screen = it.display
                    val now = if (screen.screenWidth == original.screenWidth && screen.screenHeight == original.screenHeight) {
                        original
                    } else {
                        // Turned or folded: the same video, with the new screen fitted inside it.
                        original.fitting(screen.screenWidth, screen.screenHeight)
                    }
                    if (now != display) {
                        display = now
                        // What was drawn points at the old layout.
                        withContext(Dispatchers.Main.immediate) { closeInk() }
                    }
                    if (backgroundSince.value == background && inputGeneration == generation) {
                        val stamp = System.nanoTime()
                        detail = video.send(it.bitmap, now, cursor, peer, stamp)
                        synchronized(frameTimes) {
                            frameTimes.addLast(stamp / 1_000_000)
                            while (frameTimes.size > KEPT_FRAMES) frameTimes.removeFirst()
                        }
                        sentGeneration = generation
                        frameFor = background
                    }
                }
                if (started >= sampleAt) {
                    sampleAt = started + 2_000
                    peer.sampleMedia()
                    if (started - startedAt > 5_000) {
                        streamProblem = peer.mediaStats?.problem(microphoneProblem == null, factory.screenLevel.hasSignal)
                    }
                }
                delay(FRAME_MS - (SystemClock.elapsedRealtime() - started))
            }
        } finally {
            pauses.cancel()
            listening.cancel()
            video.close()
        }
    }

    /** A frame without our bar ([paintUnderBar]). Android allows one screenshot per 333 ms and refuses protected apps. */
    private suspend fun capture(): ScreenFrame {
        var last = 0
        repeat(CAPTURE_TRIES) {
            when (val shot = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { screenshot() } ?: Shot.Failed(-1)) {
                is Shot.Taken -> {
                    seesThroughBar = paintUnderBar(shot.bitmap)
                    return ScreenFrame.scaled(shot.bitmap)
                }
                is Shot.Failed -> {
                    last = shot.code
                    if (last == AccessibilityService.ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        throw SkydiveFailure(tr("This app blocks screen capture, so the session ended. Do this part yourself.", "이 앱은 화면 캡처를 막아 두어서 세션을 끝냈어요. 이 앱에서는 직접 진행해 주세요."))
                    }
                    delay(FRAME_MS)
                }
            }
        }
        throw SkydiveFailure(tr("Couldn't capture the screen ($last).", "화면을 캡처하지 못했어요($last)."))
    }

    /**
     * Paints the windows under the bar over it in [frame], so Skydive sees the app as if the bar were not there.
     * False when that is not possible (before Android 14, or a window that cannot be captured on its own).
     */
    private suspend fun paintUnderBar(frame: Bitmap): Boolean {
        val covered = withContext(Dispatchers.Main.immediate) { bar.bounds() } ?: return true
        if (Build.VERSION.SDK_INT < 34) return false
        val under = service.windows
            .filter { it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY }
            .map { it to Rect().also(it::getBoundsInScreen) }
            .filter { (_, at) -> Rect.intersects(at, covered) }
            .sortedBy { (window, _) -> window.layer }
        if (under.none { (_, at) -> at.contains(covered) }) return false
        val shots = mutableListOf<Pair<Bitmap, Rect>>()
        try {
            for ((window, at) in under) {
                val shot = withTimeoutOrNull(CAPTURE_TIMEOUT_MS) { screenshot(window.id) } as? Shot.Taken ?: return false
                shots += shot.bitmap to at
                // Only a capture of exactly the window's own area can be placed without guessing.
                if (shot.bitmap.width != at.width() || shot.bitmap.height != at.height()) return false
            }
            val canvas = Canvas(frame)
            canvas.clipRect(covered)
            for ((bitmap, at) in shots) canvas.drawBitmap(bitmap, at.left.toFloat(), at.top.toFloat(), null)
            return true
        } finally {
            shots.forEach { it.first.recycle() }
        }
    }

    private sealed interface Shot {
        class Taken(val bitmap: Bitmap) : Shot

        class Failed(val code: Int) : Shot
    }

    /** The whole display, or one window without anything above it (Android 14+). */
    private suspend fun screenshot(window: Int? = null): Shot {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return Shot.Failed(-1)
        return screenshotApi30(window)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun screenshotApi30(window: Int?): Shot = suspendCancellableCoroutine { cont ->
        val callback =
            object : AccessibilityService.TakeScreenshotCallback {
                override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                    val bitmap = screenshot.hardwareBuffer.use { buffer ->
                        runCatching {
                            val hardware = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            hardware?.copy(Bitmap.Config.ARGB_8888, true).also { hardware?.recycle() }
                        }.getOrNull()
                    }
                    if (cont.isActive) cont.resume(bitmap?.let(Shot::Taken) ?: Shot.Failed(-2)) else bitmap?.recycle()
                }

                override fun onFailure(errorCode: Int) {
                    if (cont.isActive) cont.resume(Shot.Failed(errorCode))
                }
            }
        if (window != null && Build.VERSION.SDK_INT >= 34) {
            service.takeScreenshotOfWindow(window, CAPTURE_EXECUTOR, callback)
        } else {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, CAPTURE_EXECUTOR, callback)
        }
    }

    /** The panel holds the keyboard while the user writes in it; Skydive's input would go there. */
    private suspend fun waitForTyping() {
        if (!bar.typing.value) return
        withTimeoutOrNull(TYPING_WAIT_MS) { bar.typing.first { !it } }
            ?: withContext(Dispatchers.Main.immediate) { bar.collapse() }
        delay(FOCUS_RETURNS_MS)
    }

    override suspend fun prepare(command: PortalCommand) {
        waitForTyping()
        checkScreen()
        requireSeen(command)
    }

    override suspend fun confirm(title: String, detail: String?): Boolean =
        ask(RiskCategory.CHANGE, listOfNotNull(title, detail).joinToString("\n"))

    private suspend fun ask(category: RiskCategory, summary: String): Boolean =
        withContext(Dispatchers.Main.immediate) {
            withTimeoutOrNull(CONFIRM_TIMEOUT_MS) { gate.confirm(category, summary) } == true
        }

    /** Whether [command]'s fingers come down on the bar; they belong to the app under it. */
    private suspend fun startsOnBar(command: PortalCommand): Boolean {
        val covered = withContext(Dispatchers.Main.immediate) { bar.bounds() } ?: return false
        fun hit(x: String, y: String): Boolean {
            val px = command.params[x]?.jsonPrimitive?.int ?: return false
            val py = command.params[y]?.jsonPrimitive?.int ?: return false
            return covered.contains(px, py)
        }
        return hit("x", "y") || hit("startX", "startY") || hit("startAX", "startAY") || hit("startBX", "startBY")
    }

    /**
     * Skydive acts on what it saw. When the last frame could not show what is under the bar, the bar moves away and
     * Skydive looks again, instead of touching something it never saw.
     */
    private suspend fun requireSeen(command: PortalCommand) {
        if (seesThroughBar || !startsOnBar(command)) return
        withContext(Dispatchers.Main.immediate) { bar.stepAside() }
        throw SkydiveRejected("the user's floating bar covered that spot and has just moved away; look at the next frame and try again")
    }

    override suspend fun perform(command: PortalCommand) {
        checkScreen()
        if (!peer.connected) throw SkydiveDisconnected()
        requireSeen(command)
        val done = if (startsOnBar(command)) {
            withContext(Dispatchers.Main.immediate) { bar.passThrough { dispatch(command) } }
        } else {
            dispatch(command)
        }
        inputGeneration++
        if (!done) throw SkydiveRejected("the phone did not accept the input")
    }

    private suspend fun dispatch(command: PortalCommand): Boolean {
        fun int(key: String) = command.params.getValue(key).jsonPrimitive.int
        return when (command.method) {
            "tap" -> {
                val count = command.params["count"]?.jsonPrimitive?.int ?: 1
                if (count > 1) controller.multiTap(int("x"), int("y"), count) else controller.tap(int("x"), int("y"))
            }
            "swipe" -> {
                val (x1, y1, x2, y2) = listOf(int("startX"), int("startY"), int("endX"), int("endY"))
                if (x1 == x2 && y1 == y2) controller.longPress(x1, y1) else controller.swipe(x1, y1, x2, y2, int("duration").toLong())
            }
            "pinch" -> {
                fun span(p: String) = hypot((int("${p}AX") - int("${p}BX")).toDouble(), (int("${p}AY") - int("${p}BY")).toDouble())
                val zoomIn = span("end") > span("start")
                controller.pinch((int("startAX") + int("startBX")) / 2, (int("startAY") + int("startBY")) / 2, zoomIn, int("duration").toLong())
            }
            "global" -> controller.globalAction(if (int("action") == ScreenPrimitives.GLOBAL_HOME) GlobalAction.HOME else GlobalAction.BACK)
            "keyboard/input" -> edit { text, start, end ->
                val typed = String(Base64.getDecoder().decode(command.params.getValue("base64_text").jsonPrimitive.content))
                text.replaceRange(start, end, typed) to start + typed.length
            }
            "keyboard/key" -> when (int("key_code")) {
                ScreenPrimitives.KEYCODE_ENTER -> focused().performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                ScreenPrimitives.KEYCODE_BACKSPACE -> edit { text, start, end ->
                    // A whole code point, so an emoji is never cut in half.
                    val from = if (start < end || start == 0) start else text.offsetByCodePoints(start, -1)
                    text.removeRange(from, end) to from
                }
                else -> throw SkydiveRejected("that key is unavailable on this phone")
            }
            else -> false
        }
    }

    private fun focused(): AccessibilityNodeInfo {
        val node = service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (node == null || !node.isEditable) throw SkydiveRejected("no text field is focused; tap one first")
        if (node.isPassword) throw SkydiveRejected("only the user may type in a password field")
        return node
    }

    /** Replaces the focused field's text with what [change] makes of it and the selection, then sets the cursor. */
    private fun edit(change: (text: String, start: Int, end: Int) -> Pair<String, Int>): Boolean {
        val node = focused()
        val text = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val a = node.textSelectionStart.takeIf { it in 0..text.length } ?: text.length
        val b = node.textSelectionEnd.takeIf { it in 0..text.length } ?: a
        val (next, at) = change(text, minOf(a, b), maxOf(a, b))
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, next) }
        if (!node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return false
        val selection = Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, at)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, at)
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, selection)
        return true
    }

    override fun send(event: String) = peer.send(event)

    override fun moveCursor(x: Int, y: Int) {
        cursor = ScreenPoint(x, y)
    }

    override suspend fun showReply(text: String, update: Boolean) = withContext(Dispatchers.Main.immediate) { bar.reply(text, update) }

    override suspend fun showNotice(text: String) = withContext(Dispatchers.Main.immediate) { bar.notice(text) }

    override suspend fun showInput(visual: InputVisual): Unit = withContext(Dispatchers.Main.immediate) {
        // Marks point at the old position once the page moves.
        if (visual !is InputVisual.Tap) ink?.fadeOut()
        inkLayer().show(visual)
    }

    override suspend fun draw(ink: SkydiveInk): String? = withContext(Dispatchers.Main.immediate) {
        overlayProblem?.takeIf { ink != SkydiveInk.Clear }?.let { return@withContext it }
        if (!inkLayer().draw(ink)) return@withContext "Android refused the drawing overlay"
        // The answer is on the screen itself now; saying it beside the orb too would only cover more of the app.
        if (ink is SkydiveInk.Mark && ink.label != null) bar.hidePeek()
        null
    }

    private fun inkLayer() = ink ?: SkydiveInkOverlay(service, display, detail = { detail }, bubble = { bar.bounds() }, hidden = bar.reading).also { ink = it }

    private fun closeInk() {
        ink?.close()
        ink = null
        detail = null
    }

    override suspend fun close() {
        withContext(Dispatchers.Main.immediate) { closeInk() }
        withContext(Dispatchers.Default) { if (::peer.isInitialized) peer.close() }
    }

    /** Turns screenshots into I420 video frames with Skydive's cursor drawn in (from freefall's ScreenVideo). */
    private class Video(display: SkydiveDisplay) {
        private val image = Bitmap.createBitmap(display.width, display.height, Bitmap.Config.ARGB_8888)
        private val canvas = Canvas(image)
        private val rgba = ByteBuffer.allocateDirect(image.byteCount)
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }

        fun send(bitmap: Bitmap, display: SkydiveDisplay, pointer: ScreenPoint?, peer: SkydivePeer, stampNanos: Long): ScreenDetail {
            if (display.contentWidth != image.width || display.contentHeight != image.height) canvas.drawColor(Color.BLACK)
            canvas.drawBitmap(bitmap, null, Rect(display.left, display.top, display.left + display.contentWidth, display.top + display.contentHeight), null)
            pointer?.let {
                for ((color, width) in listOf(Color.BLACK to 4f, Color.WHITE to 2f)) {
                    paint.color = color
                    paint.strokeWidth = width
                    canvas.drawCircle(it.x.toFloat(), it.y.toFloat(), 7f, paint)
                }
            }
            rgba.clear()
            image.copyPixelsToBuffer(rgba)
            rgba.rewind()
            val buffer = JavaI420Buffer.allocate(image.width, image.height)
            val frame = VideoFrame(buffer, 0, stampNanos)
            try {
                YuvHelper.ABGRToI420(
                    rgba, image.rowBytes, buffer.dataY, buffer.strideY, buffer.dataU, buffer.strideU,
                    buffer.dataV, buffer.strideV, image.width, image.height,
                )
                peer.frame(frame)
                return ScreenDetail(display, buffer.dataY, buffer.strideY)
            } finally {
                frame.release()
            }
        }

        fun close() = image.recycle()
    }

    private companion object {
        const val FRAME_MS = 350L

        /** About two minutes of frames: Skydive acts on recent ones. */
        const val KEPT_FRAMES = 360
        const val CAPTURE_TRIES = 4
        const val CAPTURE_TIMEOUT_MS = 2_000L
        const val CONFIRM_TIMEOUT_MS = 60_000L
        const val TYPING_WAIT_MS = 30_000L
        const val FOCUS_RETURNS_MS = 250L
        val CAPTURE_EXECUTOR = Dispatchers.IO.asExecutor()
    }
}
