package com.phoneuse.skydive

import android.app.KeyguardManager
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import com.phoneuse.agent.DeviceController
import com.phoneuse.agent.GlobalAction
import com.phoneuse.agent.Screenshot
import com.phoneuse.agent.UserGate
import com.phoneuse.i18n.tr
import com.phoneuse.live.LiveAudio
import com.phoneuse.live.LiveCall
import com.phoneuse.live.LivePanel
import com.phoneuse.live.LivePeer
import com.phoneuse.live.LiveProtocol
import com.phoneuse.live.LiveScreen
import com.phoneuse.live.connectLive
import com.phoneuse.screen.ImageLimits
import com.phoneuse.screen.ScreenSnapshot
import com.phoneuse.screen.UiNode
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.skydive.bubble.SkydiveBubble
import com.phoneuse.skydive.overlay.SkydiveInkOverlay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient

/** Host UI/window adapter so [GeminiLiveSkydiveSession] stays testable on pure JVM without Android windows. */
internal interface SkydiveHost {
    fun isScreenAvailable(): Boolean
    suspend fun isBubbleCovered(x: Int, y: Int): Boolean
    suspend fun stepBubbleAside()
    suspend fun <T> passThroughBubble(block: suspend () -> T): T
    fun showTapVisual(visual: InputVisual)
    fun closeVisual()
    fun setStatus(line: String, busy: Boolean)
    fun showReply(text: String, update: Boolean)
    fun showNotice(text: String)
    fun setVoice(on: Boolean)
    fun isTyping(): Boolean
}

/** Audio adapter over [LiveAudio] so unit tests can drive PCM / barge-in without Android AudioRecord/AudioTrack. */
internal interface LiveAudioPort {
    fun enqueue(pcm: ByteArray)
    fun interrupt()
    fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean)
    suspend fun record(onLevel: (Float) -> Unit, onSpeechBargeIn: () -> Unit, send: (ByteArray) -> Unit)
    suspend fun playback()
}

internal class AndroidLiveAudioPort(
    private val audio: LiveAudio = LiveAudio(),
) : LiveAudioPort {
    override fun enqueue(pcm: ByteArray) = audio.enqueue(pcm)
    override fun interrupt() = audio.interrupt()
    override fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) =
        audio.onServerTurnBoundary(interrupted, turnComplete, generationComplete)

    override suspend fun record(onLevel: (Float) -> Unit, onSpeechBargeIn: () -> Unit, send: (ByteArray) -> Unit) =
        audio.record(onLevel = onLevel, onSpeechBargeIn = onSpeechBargeIn, send = send)

    override suspend fun playback() = audio.playback()
}

internal class BubbleSkydiveHost(
    private val service: PhoneUseAccessibilityService,
    private val bubble: SkydiveBubble,
    private val mainScope: CoroutineScope,
) : SkydiveHost {
    private val keyguard = checkNotNull(service.getSystemService(KeyguardManager::class.java))
    private val power = checkNotNull(service.getSystemService(PowerManager::class.java))
    private val windowManager = checkNotNull(service.getSystemService(WindowManager::class.java))
    private var ink: SkydiveInkOverlay? = null

    override fun isScreenAvailable(): Boolean =
        PhoneUseAccessibilityService.instance === service && !keyguard.isKeyguardLocked && power.isInteractive

    override suspend fun isBubbleCovered(x: Int, y: Int): Boolean =
        withContext(Dispatchers.Main.immediate) { bubble.bounds()?.contains(x, y) == true }

    override suspend fun stepBubbleAside() {
        withContext(Dispatchers.Main.immediate) { bubble.stepAside() }
    }

    override suspend fun <T> passThroughBubble(block: suspend () -> T): T =
        withContext(Dispatchers.Main.immediate) { bubble.passThrough { block() } }

    override fun showTapVisual(visual: InputVisual) {
        mainScope.launch(Dispatchers.Main.immediate) {
            val layer = ink ?: currentDisplay().let { d ->
                SkydiveInkOverlay(
                    service = service,
                    display = d,
                    detail = { null },
                    bubble = { bubble.bounds() },
                    hidden = bubble.reading,
                ).also { ink = it }
            }
            layer.show(visual)
        }
    }

    override fun closeVisual() {
        mainScope.launch(Dispatchers.Main.immediate) {
            ink?.close()
            ink = null
        }
    }

    override fun setStatus(line: String, busy: Boolean) {
        mainScope.launch(Dispatchers.Main.immediate) { bubble.setStatus(line, busy) }
    }

    override fun showReply(text: String, update: Boolean) {
        mainScope.launch(Dispatchers.Main.immediate) { bubble.reply(text, update) }
    }

    override fun showNotice(text: String) {
        mainScope.launch(Dispatchers.Main.immediate) { bubble.notice(text) }
    }

    override fun setVoice(on: Boolean) {
        mainScope.launch(Dispatchers.Main.immediate) { bubble.setVoice(on) }
    }

    override fun isTyping(): Boolean = bubble.typing.value

    private fun currentDisplay(): SkydiveDisplay {
        val w: Int
        val h: Int
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            w = bounds.width().coerceAtLeast(1)
            h = bounds.height().coerceAtLeast(1)
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(dm)
            w = dm.widthPixels.coerceAtLeast(1)
            h = dm.heightPixels.coerceAtLeast(1)
        }
        return SkydiveDisplay(w, h, w, h)
    }
}

/**
 * 4-stream Gemini Live WebSocket Skydive session:
 * 1. Outgoing 16 kHz PCM mic chunks (100 ms / 3200 bytes) + live `micLevel`
 * 2. Outgoing 1 FPS ~720p JPEG screen frames (pausing over own app / protected screens)
 * 3. Incoming 24 kHz PCM audio playback + dual barge-in
 * 4. Async tool execution (`tap`, `type`, `scroll`, `swipe`, `back`, `home`, `open_app`) + `outputTranscription` replies
 */
internal class GeminiLiveSkydiveSession(
    private val http: OkHttpClient,
    private val keys: List<String>,
    private val model: String,
    private val controller: DeviceController,
    private val host: SkydiveHost,
    private val riskGate: UserGate,
    private val backgroundSince: StateFlow<Long?>,
    val hasMicrophone: Boolean,
    talk: Boolean,
    private val audio: LiveAudioPort = AndroidLiveAudioPort(),
    private val endpoint: String = LiveProtocol.ENDPOINT,
    private val frameIntervalMs: Long = FRAME_MS,
    private val syntheticGraceMs: Long = SYNTHETIC_TOUCH_GRACE_MS,
    private val nowMs: () -> Long = SystemClock::elapsedRealtime,
) {
    @Volatile var micLevel: Float = 0f
        private set

    private val talking = MutableStateFlow(talk && hasMicrophone)
    val voice: Boolean get() = talking.value

    private val paused = MutableStateFlow(false)
    val isPaused: Boolean get() = paused.value

    private val _progress = MutableStateFlow<SessionProgress?>(null)
    val progress: StateFlow<SessionProgress?> = _progress.asStateFlow()

    private val instructions = Channel<String>(Channel.UNLIMITED)
    private val steps = mutableListOf<PhoneActionStep>()
    private val replies = mutableListOf<String>()
    private val turnTranscript = StringBuilder()
    private var turnReplyActive = false
    private var turnTranscriptSource: String? = null
    private var effects = 0

    @Volatile private var lastSyntheticTouchAt = Long.MIN_VALUE
    @Volatile private var sessionJob: Job? = null
    @Volatile private var stopped = false

    private val panel = LivePanel(control = true)
    private val passThroughDevice = object : DeviceController by controller {
        override suspend fun tap(x: Int, y: Int): Boolean =
            host.passThroughBubble { controller.tap(x, y) }

        override suspend fun longPress(x: Int, y: Int): Boolean =
            host.passThroughBubble { controller.longPress(x, y) }

        override suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean =
            host.passThroughBubble { controller.swipe(x1, y1, x2, y2, durationMs) }

        override suspend fun scroll(node: UiNode?, direction: String): Boolean =
            host.passThroughBubble { controller.scroll(node, direction) }

        override suspend fun setText(node: UiNode, text: String): Boolean =
            host.passThroughBubble { controller.setText(node, text) }

        override suspend fun screenshot(limits: ImageLimits): Screenshot? =
            controller.screenshot(limits)

        override suspend fun confirmationSnapshot(): ScreenSnapshot =
            controller.confirmationSnapshot()

        override suspend fun globalAction(action: GlobalAction): Boolean =
            controller.globalAction(action)
    }

    private val liveScreen = LiveScreen(
        device = passThroughDevice,
        panel = panel,
        unlocked = { host.isScreenAvailable() && backgroundSince.value != null && !paused.value },
        covered = { px ->
            val covered = host.isBubbleCovered(px.x, px.y)
            if (covered) host.stepBubbleAside()
            covered
        },
        confirmEachStep = false,
        riskGate = riskGate,
        onTapVisual = { visual -> host.showTapVisual(visual) },
        onSyntheticTouch = { lastSyntheticTouchAt = nowMs() },
    )

    fun setVoice(on: Boolean): Boolean {
        talking.value = on && hasMicrophone
        if (talking.value && paused.value) resume()
        host.setVoice(voice)
        return voice
    }

    fun followUp(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (paused.value) resume()
        instructions.trySend(trimmed)
    }

    fun resume() {
        if (!paused.value) return
        paused.value = false
        emitProgress(SessionPhase.LISTENING, idleStatus())
    }

    /** Instant pause when the user touches outside the bubble outside the synthetic-touch grace window. */
    fun onUserTouchOutside() {
        val lastSyn = lastSyntheticTouchAt
        if (lastSyn != Long.MIN_VALUE && nowMs() - lastSyn < syntheticGraceMs) return
        if (paused.value) return
        paused.value = true
        micLevel = 0f
        audio.interrupt()
        finalizeTurn()
        val msg = pausedStatus()
        emitProgress(SessionPhase.LISTENING, msg)
        host.showNotice(tr("Paused — tap mic or send a message to resume.", "일시 정지됐어요 · 말하거나 메시지를 보내면 이어서 해요."))
    }

    fun stop() {
        stopped = true
        sessionJob?.cancel()
    }

    suspend fun run(goal: String): SessionResult = supervisorScope {
        if (keys.isEmpty()) {
            val reason = tr("Add a Gemini API key first.", "Gemini API 키를 먼저 입력해 주세요.")
            return@supervisorScope SessionResult(SessionOutcome.FAILED, reason, 0, emptyList())
        }
        emitProgress(SessionPhase.CONNECTING, tr("Connecting to Gemini Live…", "Gemini Live에 연결하는 중…"))

        var initialGoalPending = goal.trim().takeIf { it.isNotEmpty() }
        var lastError: Exception? = null
        val peer = object : LivePeer {
            override suspend fun stream(send: (String) -> Unit) = coroutineScope {
                emitProgress(SessionPhase.LISTENING, idleStatus())
                initialGoalPending?.let { initial ->
                    initialGoalPending = null
                    emitProgress(SessionPhase.THINKING, tr("Thinking…", "생각하는 중…"))
                    send(LiveProtocol.text(initial))
                }
                val bgWatcher = launch {
                    backgroundSince.collect { bg ->
                        if (bg == null) host.closeVisual()
                    }
                }
                val micJob = launch {
                    combine(talking, backgroundSince, paused) { talk, bg, isPaused ->
                        talk && bg != null && !isPaused
                    }.distinctUntilChanged().collectLatest { enabled ->
                        if (enabled) {
                            audio.record(
                                onLevel = { micLevel = it },
                                onSpeechBargeIn = {
                                    host.closeVisual()
                                    emitProgress(SessionPhase.LISTENING, idleStatus())
                                },
                            ) { pcm -> send(LiveProtocol.media(pcm, false)) }
                        } else {
                            micLevel = 0f
                            send(LiveProtocol.AUDIO_END)
                        }
                    }
                }
                val textJob = launch {
                    for (text in instructions) {
                        finalizeTurn()
                        emitProgress(SessionPhase.THINKING, tr("Thinking…", "생각하는 중…"))
                        send(LiveProtocol.text(text))
                    }
                }
                val playJob = launch { audio.playback() }
                try {
                    while (isActive) {
                        panel.editing.value = host.isTyping()
                        if (backgroundSince.value != null && !paused.value && host.isScreenAvailable()) {
                            liveScreen.frame { jpeg -> send(LiveProtocol.media(jpeg, true)) }
                        }
                        delay(frameIntervalMs)
                    }
                } finally {
                    bgWatcher.cancel()
                    micJob.cancel()
                    textJob.cancel()
                    playJob.cancel()
                }
            }

            override fun play(pcm: ByteArray) {
                if (!paused.value) audio.enqueue(pcm)
            }

            override fun interrupt() {
                audio.interrupt()
                finalizeTurn()
            }

            override fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) {
                audio.onTurnBoundary(interrupted, turnComplete, generationComplete)
                if (interrupted || turnComplete || generationComplete) {
                    finalizeTurn()
                    if (!paused.value) emitProgress(SessionPhase.LISTENING, idleStatus())
                }
            }

            override fun onTranscript(source: String, text: String) {
                if (source == "input") return
                if (source == "model" && turnTranscriptSource == "output") return
                if (source == "output" && turnTranscriptSource == "model") {
                    turnTranscript.clear()
                    turnReplyActive = false
                }
                turnTranscriptSource = source
                turnTranscript.append(text)
                val full = turnTranscript.toString().trim()
                if (full.isEmpty()) return
                val update = turnReplyActive
                if (update) {
                    replies[replies.lastIndex] = full
                } else {
                    replies += full
                    turnReplyActive = true
                }
                host.showReply(full, update = update)
                emitProgress(SessionPhase.LISTENING, full)
            }

            override suspend fun perform(call: LiveCall): String {
                if (paused.value) {
                    steps += PhoneActionStep(steps.size + 1, call.name, call.name, "not_dispatched")
                    emitProgress(SessionPhase.LISTENING, pausedStatus())
                    return "Paused by user touch. Wait for the user to resume."
                }
                panel.editing.value = host.isTyping()
                emitProgress(SessionPhase.ACTING, actionLabel(call))
                val result = liveScreen.perform(call)
                val ok = result.startsWith("Dispatched") || result == "Highlighted only."
                if (result.startsWith("Dispatched")) effects++
                steps += PhoneActionStep(
                    number = steps.size + 1,
                    kind = call.name,
                    detail = actionLabel(call),
                    status = if (ok) "ok" else "not_dispatched",
                )
                emitProgress(SessionPhase.LISTENING, if (paused.value) pausedStatus() else idleStatus())
                return result
            }
        }

        val work = async(start = CoroutineStart.LAZY) {
            for (key in keys) {
                if (stopped) break
                try {
                    connectLive(
                        http = http,
                        key = key,
                        control = true,
                        peer = peer,
                        endpoint = endpoint,
                        model = model,
                        extraInstruction = SKYDIVE_EXTRA_INSTRUCTION,
                    )
                    lastError = null
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = e
                }
            }
            if (lastError != null && !stopped) {
                val summary = tr(
                    "Live ended. Check your Gemini key, model access, network and mic.",
                    "Live가 종료됐어요. Gemini 키, 모델 사용 권한, 네트워크와 마이크를 확인해 주세요.",
                )
                return@async SessionResult(
                    SessionOutcome.FAILED,
                    summary,
                    effects,
                    steps.toList(),
                    replies.lastOrNull(),
                    replies.toList(),
                )
            }
            val summary = if (effects > 0) tr("Done ($effects actions).", "마쳤어요 · 조작 ${effects}번") else tr("Done.", "다 했어요.")
            SessionResult(SessionOutcome.COMPLETED, summary, effects, steps.toList(), replies.lastOrNull(), replies.toList())
        }
        sessionJob = work
        if (stopped) work.cancel()

        try {
            work.await()
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (stopped) {
                val summary = if (effects > 0) tr("Stopped ($effects actions).", "중단했어요 · 조작 ${effects}번") else tr("Stopped.", "중단했어요.")
                SessionResult(SessionOutcome.COMPLETED, summary, effects, steps.toList(), replies.lastOrNull(), replies.toList())
            } else {
                throw e
            }
        } finally {
            sessionJob = null
            withContext(NonCancellable) {
                micLevel = 0f
                audio.interrupt()
                host.closeVisual()
                instructions.close()
                _progress.value = null
            }
        }
    }

    private fun finalizeTurn() {
        turnTranscript.clear()
        turnReplyActive = false
        turnTranscriptSource = null
    }

    private fun idleStatus(): String =
        if (voice) tr("Listening and watching", "듣고 보는 중")
        else tr("Watching the screen", "화면을 보는 중")

    private fun pausedStatus(): String =
        tr("Paused · tap mic or type to resume", "일시 정지 · 말하거나 입력하면 재개돼요")

    private fun emitProgress(phase: SessionPhase, statusLine: String) {
        val snapshot = SessionProgress(
            phase = phase,
            statusLine = statusLine,
            latestReply = replies.lastOrNull(),
            steps = steps.toList(),
            effects = effects,
            replies = replies.toList(),
        )
        _progress.value = snapshot
        host.setStatus(statusLine, busy = phase == SessionPhase.ACTING || phase == SessionPhase.THINKING)
    }

    private fun actionLabel(call: LiveCall): String = when (call.name) {
        "tap" -> "tap"
        "type", "type_text" -> "type"
        "scroll" -> "scroll"
        "swipe" -> "swipe"
        "back" -> "back"
        "home" -> "home"
        "open_app" -> "open_app"
        "point" -> "point"
        else -> call.name
    }

    companion object {
        const val FRAME_MS = 1_000L
        const val SYNTHETIC_TOUCH_GRACE_MS = 1_200L
        private const val SKYDIVE_EXTRA_INSTRUCTION =
            "You are floating over the phone in Skydive mode. Use tap, type, scroll, swipe, back, home, and open_app to carry out requests. " +
                "Spoken replies are transcribed automatically for the user."
    }
}
