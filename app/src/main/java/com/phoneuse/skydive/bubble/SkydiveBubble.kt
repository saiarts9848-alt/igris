package com.phoneuse.skydive.bubble

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets as ComposeInsets
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.phoneuse.i18n.tr
import com.phoneuse.overlay.AgentUiState
import com.phoneuse.overlay.CardSink
import com.phoneuse.overlay.DockCard
import com.phoneuse.skydive.overlay.OverlayComposeView
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Skydive over the other apps: a floating orb that stays between sessions. A tap opens the panel (type, talk, stop),
 * a long press talks at once, and a drag moves it. What Skydive says and asks shows beside the orb.
 *
 * This class is the two windows, the orb and the card that opens at it: where they are, whether they take touches and
 * the keyboard. The orb has its own because a window that grows jumps for a frame. [BubbleState] is what they show and
 * [BubbleCard] how. Skydive does not see any of it (ScreenCamera paints what is under it into the video) and
 * gestures go through it ([passThrough]), so it never has to be moved for the agent. Main thread only.
 */
internal class SkydiveBubble(
    private val service: AccessibilityService,
    private val actions: Actions,
    /** How loud the microphone is now, 0 to 1. */
    private val level: () -> Float,
) : CardSink {
    interface Actions {
        fun submit(text: String)
        fun toggleVoice()
        fun stop()
        fun openChat()
        fun openSettings()
        fun close()
    }

    override val state = MutableStateFlow(AgentUiState())
    override var onCardResult: (id: Long, result: String) -> Boolean = { _, _ -> false }
    override var onClosed: () -> Unit = {}
    var onUserTouchOutside: () -> Unit = {}

    @Volatile
    override var isClosed = false
        private set

    override fun setBlocking(enabled: Boolean) = Unit

    private val manager = service.getSystemService(WindowManager::class.java)
    private var scope: CoroutineScope? = null
    private var current by mutableStateOf(BubbleState())
    private var shown: BubbleState
        get() = current
        set(value) {
            current = value
            sync()
        }
    private var visible = true
    private var draft by mutableStateOf(TextFieldValue())
    private var dock by mutableStateOf(OrbDock(y = screen().height() / 3))

    /** Bumped to take the keyboard away from the field. */
    private var focusClears by mutableIntStateOf(0)
    private var peekTimer: Job? = null
    private var settling: Job? = null

    private val _typing = MutableStateFlow(false)

    /** The user is writing in the panel: it holds the keyboard, so Skydive waits with its own input. */
    val typing: StateFlow<Boolean> = _typing.asStateFlow()

    private val _reading = MutableStateFlow(false)

    /** The panel or a question is open. Skydive's drawing stays hidden then, so it never covers what is read or approved. */
    val reading: StateFlow<Boolean> = _reading.asStateFlow()

    private val orbSize = ((ORB + ROOM * 2).value * service.resources.displayMetrics.density).roundToInt()
    private val touch = OrbTouch()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastCardTouchAt = 0L
    private val orb = OverlayComposeView(
        service,
        onTouchOutside = {
            if (!isClosed && visible && !_reading.value) {
                mainHandler.postDelayed({
                    if (!isClosed && visible && !_reading.value &&
                        SystemClock.uptimeMillis() - lastCardTouchAt > CARD_TOUCH_GRACE_MS
                    ) {
                        onUserTouchOutside()
                    }
                }, OUTSIDE_TOUCH_SETTLE_MS)
            }
        },
    ) { Box(Modifier.padding(ROOM)) { Orb(ORB) } }
    private val card = OverlayComposeView(service, onTouchOutside = ::collapse) { Card() }
    private val orbParams = params("Skydive")
    private val cardParams = params("Skydive card")

    private fun params(name: String) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
        PixelFormat.TRANSLUCENT,
    ).apply {
        title = name
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            fitInsetsTypes = WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
            isFitInsetsIgnoringVisibility = true
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
    }

    fun show(scope: CoroutineScope) {
        this.scope = scope
        sync()
        orb.attach(manager, orbParams)
        card.attach(manager, cardParams)
        scope.launch { state.collect { sync() } }
    }

    /** Where the bubble is on the screen now; null while it is not shown. */
    fun bounds(): Rect? {
        if (isClosed) return null
        val at = IntArray(2)
        return listOf(orb, card).filter { it.isAttachedToWindow && it.visibility == View.VISIBLE && it.width > 0 }.map {
            it.getLocationOnScreen(at)
            Rect(at[0], at[1], at[0] + it.width, at[1] + it.height)
        }.reduceOrNull { all, one -> all.apply { union(one) } }
    }

    /** Runs [block] (a gesture) while touches on the bubble go to the app underneath, so Skydive can never press it. */
    suspend fun <T> passThrough(block: suspend () -> T): T {
        setFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, true, orbParams, cardParams)
        try {
            delay(FLAGS_APPLY_MS)
            return block()
        } finally {
            setFlag(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, false, orbParams, cardParams)
        }
    }

    /** Moves to the other half of the screen, off whatever it covers. */
    fun stepAside() {
        if (bounds() == null) return
        collapse()
        hidePeek()
        dock = dock.aside(screen().height())
        place()
    }

    fun setRunning(on: Boolean) {
        shown = shown.copy(running = on, busy = on && shown.busy)
        setFlag(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON, on, orbParams)
    }

    fun setVoice(on: Boolean) {
        shown = shown.copy(voice = on)
    }

    fun setStatus(line: String, busy: Boolean) {
        shown = shown.copy(status = line, busy = busy)
    }

    /** What Skydive says. [update]: the same line again, further along. */
    fun reply(text: String, update: Boolean = false) = peek(shown.replied(text, update))

    /** What the app itself has to say. */
    fun notice(text: String) = peek(shown.noticed(text))

    /** What the user wrote, here or in the chat. */
    fun said(text: String) = peek(shown.said(text))

    private fun peek(next: BubbleState) {
        shown = next
        peekTimer?.cancel()
        val line = next.peeked ?: return
        peekTimer = scope?.launch {
            delay(BubbleState.peekMillis(line.text))
            shown = shown.peekOver(line.id)
        }
    }

    /** Takes the words beside the orb away; they stay in the panel. */
    fun hidePeek() {
        shown = shown.copy(peek = null)
    }

    fun setVisible(visible: Boolean) {
        if (!visible) collapse()
        this.visible = visible
        sync()
    }

    fun close() {
        if (isClosed) return
        isClosed = true
        visible = false
        mainHandler.removeCallbacksAndMessages(null)
        onClosed()
        peekTimer?.cancel()
        settling?.cancel()
        _typing.value = false
        card.detach(manager)
        orb.detach(manager)
    }

    fun collapse() {
        if (_typing.value) focusClears++
        releaseKeyboard()
        shown = shown.closed()
    }

    private fun submit(text: String) {
        val words = text.trim()
        if (words.isEmpty()) return
        draft = TextFieldValue()
        collapse()
        actions.submit(words)
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Card() {
        val cards by state.collectAsState()
        val confirm = cards.card as? DockCard.Confirm
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        val writing by _typing.collectAsState()
        LaunchedEffect(writing) {
            if (!writing) return@LaunchedEffect
            // The window must be able to take the keyboard before it can be shown.
            delay(FOCUS_MS)
            keyboard?.show()
        }
        LaunchedEffect(focusClears) { if (focusClears > 0) focus.clearFocus() }
        // Back closes the keyboard and leaves the field focused: give the keyboard back to the app then too.
        val ime = ComposeInsets.isImeVisible
        var imeWas by remember { mutableStateOf(false) }
        LaunchedEffect(ime) {
            if (imeWas && !ime) focus.clearFocus()
            imeWas = ime
        }
        val input = BubbleInput(
            draft = draft,
            onDraft = { next ->
                // Enter on a real keyboard adds a line; here it sends. A pasted text with lines stays as it is.
                if (next.text.length == draft.text.length + 1 && next.text.endsWith("\n")) submit(next.text) else draft = next
            },
            onSend = ::submit,
            onFocus = { if (it) takeKeyboard() else releaseKeyboard() },
            onVoice = actions::toggleVoice,
            onStop = actions::stop,
            onOpen = ::open,
            onShowChat = actions::openChat,
            onSettings = actions::openSettings,
            onClose = actions::close,
            onAnswer = { answer -> confirm?.let { onCardResult(it.id, answer) } },
        )
        val density = service.resources.displayMetrics.density
        Box(
            Modifier.pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.type == PointerEventType.Press) lastCardTouchAt = SystemClock.uptimeMillis()
                    }
                }
            },
        ) {
            BubbleCard(shown, confirm, OrbSide(dock.onRight, dock.onBottom && !writing), (screen().width() / density).dp, (screen().height() / density).dp, input) { Orb(it) }
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun Orb(size: Dp) {
        val cards by state.collectAsState()
        OrbFace(
            current, asking = cards.card != null, level, size,
            Modifier.pointerInteropFilter { touch.onTouch(it) }.semantics {
                contentDescription = tr("Skydive. Tap to open, hold to talk", "Skydive. 누르면 열리고 길게 누르면 말할 수 있어요")
                role = Role.Button
                onClick { toggle(); true }
                onLongClick { actions.toggleVoice(); true }
            },
        )
    }

    /** Only what there is to show takes part of the screen. The open panel has the orb in its corner. */
    private fun sync() {
        val asking = state.value.card != null
        val panel = shown.open && !asking
        _reading.value = visible && (panel || asking)
        place()
        orb.visibility = if (visible && !panel) View.VISIBLE else View.GONE
        card.visibility = if (visible && (asking || panel || shown.peeked != null)) View.VISIBLE else View.GONE
    }

    private fun open() {
        shown = shown.opened()
    }

    /** A question waits for its answer first; behind it nothing would be seen to open. */
    private fun toggle() = when {
        state.value.card != null -> Unit
        shown.open -> collapse()
        else -> open()
    }

    /** The window takes the keyboard only while the field is in use; otherwise it stays with the app underneath. */
    private fun takeKeyboard() {
        if (_typing.value) return
        _typing.value = true
        setFlag(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, false, cardParams)
        place()
    }

    private fun releaseKeyboard() {
        if (!_typing.value) return
        _typing.value = false
        setFlag(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, true, cardParams)
        place()
    }

    /** The part of the screen the window may be in: what the system bars and the cutout leave. */
    private fun screen(): Rect {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val metrics = manager.currentWindowMetrics
            val bars = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            // Rect.inset(Insets) needs Android 12; this runs on 11 too.
            metrics.bounds.apply { set(left + bars.left, top + bars.top, right - bars.right, bottom - bars.bottom) }
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            manager.defaultDisplay.getRealMetrics(dm)
            Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
    }

    private fun setFlag(flag: Int, on: Boolean, vararg windows: WindowManager.LayoutParams) {
        for (w in windows) w.flags = if (on) w.flags or flag else w.flags and flag.inv()
        update()
    }

    @SuppressLint("RtlHardcoded")
    private fun place() {
        val side = if (dock.onRight) Gravity.RIGHT else Gravity.LEFT
        val vertical = if (dock.onBottom) Gravity.BOTTOM else Gravity.TOP
        orbParams.gravity = vertical or side
        orbParams.x = dock.x
        orbParams.y = dock.y
        // While the user writes the panel waits at the top, where no keyboard covers it.
        cardParams.gravity = (if (_typing.value) Gravity.TOP else vertical) or side
        cardParams.x = if (shown.open && state.value.card == null) dock.x else dock.x + (BESIDE.value * service.resources.displayMetrics.density).roundToInt()
        cardParams.y = if (_typing.value) 0 else dock.y
        update()
    }

    private fun update() {
        if (isClosed) return
        for ((view, params) in listOf(orb to orbParams, card to cardParams)) {
            if (view.isAttachedToWindow) runCatching { manager.updateViewLayout(view, params) }
        }
    }

    /** Glides to the nearer edge after a drag. */
    private fun settle() {
        val s = screen()
        dock = dock.dropped(orbSize, orbSize, s.width(), s.height())
        place()
        settling = scope?.launch {
            withContext(AndroidUiDispatcher.Main) {
                animate(dock.x.toFloat(), 0f, animationSpec = spring(dampingRatio = 0.8f, stiffness = 500f)) { x, _ ->
                    dock = dock.copy(x = x.roundToInt().coerceAtLeast(0))
                    place()
                }
            }
        }
    }

    /** Drag, tap and long press, in screen coordinates because the window moves under the finger. */
    private inner class OrbTouch {
        private val slop = ViewConfiguration.get(service).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private var dragging = false
        private var held = false
        private val hold = Runnable {
            held = true
            orb.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            actions.toggleVoice()
        }

        fun onTouch(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    settling?.cancel()
                    downX = e.rawX
                    downY = e.rawY
                    dragging = false
                    held = false
                    orb.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && !held && (abs(e.rawX - downX) > slop || abs(e.rawY - downY) > slop)) {
                        dragging = true
                        orb.removeCallbacks(hold)
                        hidePeek()
                    }
                    if (dragging) {
                        val s = screen()
                        dock = dock.dragged((e.rawX - lastX).roundToInt(), (e.rawY - lastY).roundToInt(), orbSize, orbSize, s.width(), s.height())
                        place()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    orb.removeCallbacks(hold)
                    if (dragging) settle() else if (!held && e.actionMasked == MotionEvent.ACTION_UP) toggle()
                }
            }
            lastX = e.rawX
            lastY = e.rawY
            return true
        }
    }

    private companion object {
        /** Time for the input dispatcher to take the new window flags (OverlayManager waits the same way). */
        const val FLAGS_APPLY_MS = 60L
        const val FOCUS_MS = 120L
        const val CARD_TOUCH_GRACE_MS = 150L
        const val OUTSIDE_TOUCH_SETTLE_MS = 32L
    }
}
