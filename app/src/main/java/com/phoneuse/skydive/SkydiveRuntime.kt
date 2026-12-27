package com.phoneuse.skydive

import android.Manifest
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.SystemClock
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.i18n.tr
import com.phoneuse.overlay.OverlayUserGate
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.skydive.bubble.SkydiveBubble
import com.phoneuse.ui.MainActivity
import com.phoneuse.ui.chat.asChatRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Drives this phone with Gemini Live WebSocket in floating Skydive mode. [open] floats the bubble; nothing connects
 * until the user types or talks there. One session at a time, and never beside an agent run. Main thread.
 */
internal object SkydiveRuntime : LiveSession, SkydiveBubble.Actions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val hasGeminiKey: StateFlow<Boolean> by lazy {
        combine(
            AppGraph.settings.providerKey(AuthMode.GEMINI),
            AppGraph.settings.geminiBackupKeys,
        ) { primary, backups ->
            primary.isNotBlank() || backups.isNotBlank()
        }
            .flowOn(Dispatchers.Default)
            .stateIn(scope, SharingStarted.Eagerly, false)
    }

    private val backgroundSince: StateFlow<Long?> by lazy {
        AppGraph.uiVisible
            .map { front -> if (front) null else System.currentTimeMillis() }
            .stateIn(scope, SharingStarted.Eagerly, null)
    }

    private val _progress = MutableStateFlow<SessionProgress?>(null)
    override val progress: StateFlow<SessionProgress?> = _progress.asStateFlow()
    private val _open = MutableStateFlow(false)

    /** The bubble floats. */
    val open: StateFlow<Boolean> = _open.asStateFlow()
    private val _leaveApp = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    /** Skydive works in the other apps: the activity goes to the back when the bubble comes up or gets an instruction. */
    val leaveApp: SharedFlow<Unit> = _leaveApp.asSharedFlow()

    /** The bubble needs something only the app's Skydive sheet can do (Gemini key, a permission). */
    val setupRequested = MutableStateFlow(false)

    val chat by lazy { SkydiveChat(AppGraph.chats, this, scope) }

    /** The chat screen's runner: the normal agent, and the Skydive session shown in its conversation. */
    val chatRunner by lazy { SkydiveChatRunner(AppGraph.runner.asChatRunner(), chat, scope) }

    private var app: Context? = null
    private var bubble: SkydiveBubble? = null
    private var bubbleJob: Job? = null
    private var live: GeminiLiveSkydiveSession? = null

    /** The next session starts a new conversation: the bubble has just come up. */
    private var fresh = true

    /** The next session starts with the microphone on. */
    private var talkFirst = false

    /** Typed before the session had a live socket. */
    private val early = mutableListOf<String>()
    private var activeAt = 0L

    fun hasMicrophone(context: Context) =
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** Why a session cannot start now, or null. */
    override fun blocker(): String? = when {
        AppGraph.runner.running.value -> tr("Start this when the current task finishes.", "지금 작업이 끝난 뒤에 시작해 주세요.")
        PhoneUseAccessibilityService.instance == null -> tr("Turn on the accessibility service first.", "접근성 서비스를 먼저 켜 주세요.")
        !hasGeminiKey.value -> tr("Add a Gemini API key first.", "Gemini API 키를 먼저 입력해 주세요.")
        else -> null
    }

    /** Floats the bubble, or opens the Skydive sheet when the Gemini key or accessibility service is missing. */
    suspend fun openOrSetUp(context: Context) {
        hasGeminiKey
        val hasKeys = AppGraph.settings.geminiKeys().isNotEmpty()
        if (!hasKeys || PhoneUseAccessibilityService.instance == null) openSettings(context) else open(context)
    }

    /** Call while one of our activities is on screen: only then may the microphone service start. */
    fun open(context: Context) {
        val service = PhoneUseAccessibilityService.instance ?: return
        app = service.applicationContext
        hasGeminiKey
        if (bubble == null) {
            backgroundSince
            fresh = true
            val shown = SkydiveBubble(service, this) { live?.micLevel ?: 0f }
            shown.onUserTouchOutside = { live?.onUserTouchOutside() }
            bubble = shown
            _open.value = true
            bubbleJob = scope.launch {
                launch {
                    PhoneUseAccessibilityService.connected.first { !it }
                    close()
                }
                // Not over our own app, where Skydive sees nothing, over the lock screen, or in a normal task's screenshots.
                launch {
                    combine(backgroundSince, AppGraph.runner.running, locked(service)) { since, task, locked -> since != null && !task && !locked }
                        .collect(shown::setVisible)
                }
                shown.show(this)
            }
        }
        enableMicrophone(context)
        _leaveApp.tryEmit(Unit)
    }

    private fun locked(context: Context) = callbackFlow {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                trySend(intent.action == Intent.ACTION_SCREEN_OFF || keyguard.isKeyguardLocked)
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        context.registerReceiver(receiver, filter)
        send(keyguard.isKeyguardLocked)
        awaitClose { context.unregisterReceiver(receiver) }
    }

    fun enableMicrophone(context: Context) {
        if (bubble != null && hasMicrophone(context) && !SkydiveService.ready.value) SkydiveService.start(context.applicationContext)
    }

    /** Ends any session and takes the bubble away. */
    override fun close() {
        stop()
        val shown = bubble ?: return
        bubble = null
        _open.value = false
        bubbleJob?.cancel()
        shown.close()
        app?.let(SkydiveService::stop)
    }

    override fun submit(text: String) {
        if (chat.running.value) chat.followUp(text) else begin(text, talk = false)
    }

    override fun toggleVoice() {
        val session = live
        when {
            !chat.running.value -> withMicrophone { begin("", talk = true) }
            session == null -> Unit // still starting
            session.hasMicrophone -> {
                if (session.isPaused) {
                    session.resume()
                    bubble?.setVoice(session.setVoice(true))
                } else {
                    bubble?.setVoice(session.setVoice(!session.voice))
                }
            }
            // This session began before the microphone was allowed.
            else -> withMicrophone {
                scope.launch {
                    chat.stopAndWait()
                    begin("", talk = true)
                }
            }
        }
    }

    private fun begin(text: String, talk: Boolean) {
        val blocked = blocker()
        if (blocked != null) {
            bubble?.said(text)
            bubble?.notice(blocked)
            if (!hasGeminiKey.value) openSettings()
            return
        }
        talkFirst = talk
        if (chat.start(if (fresh) null else chat.activeConversation.value, text)) fresh = false
    }

    private fun withMicrophone(block: () -> Unit) {
        val service = PhoneUseAccessibilityService.instance ?: return
        if (!hasMicrophone(service)) return openSettings()
        if (SkydiveService.ready.value) return block()
        scope.launch {
            service.startActivity(Intent(service, SkydiveLaunchActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val ready = withTimeoutOrNull(MICROPHONE_WAIT_MS) { SkydiveService.ready.first { it } } != null
            if (ready) block() else bubble?.notice(tr("Couldn't turn on the microphone. Try again.", "마이크를 켜지 못했어요. 다시 시도해 주세요."))
        }
    }

    override fun openChat() {
        val service = PhoneUseAccessibilityService.instance ?: return
        val id = chat.activeConversation.value.takeUnless { fresh }
        if (id != null) MainActivity.open(service, id) else openApp(service)
    }

    override fun openSettings() {
        PhoneUseAccessibilityService.instance?.let(::openSettings)
    }

    private fun openSettings(context: Context) {
        setupRequested.value = true
        openApp(context)
    }

    private fun openApp(context: Context) =
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))

    override suspend fun run(goal: String): SessionResult {
        val service = PhoneUseAccessibilityService.instance
        val shown = bubble
        if (service == null || shown == null) return failed(tr("Skydive was closed.", "Skydive를 닫았어요."))
        val keys = AppGraph.settings.geminiKeys()
        if (keys.isEmpty()) return failed(tr("Add a Gemini API key first.", "Gemini API 키를 먼저 입력해 주세요."))
        if (AppGraph.runner.running.value) return failed(tr("Start this when the current task finishes.", "지금 작업이 끝난 뒤에 시작해 주세요."))
        val liveModel = AppGraph.settings.liveModel.first()
        val hasMicrophone = hasMicrophone(service) && SkydiveService.ready.value
        val host = BubbleSkydiveHost(service, shown, scope)
        val session = GeminiLiveSkydiveSession(
            http = AppGraph.http,
            keys = keys,
            model = liveModel,
            controller = service.controller,
            host = host,
            riskGate = OverlayUserGate(shown),
            backgroundSince = backgroundSince,
            hasMicrophone = hasMicrophone,
            talk = talkFirst,
        )
        talkFirst = false
        live = session
        activeAt = SystemClock.elapsedRealtime()
        early.forEach(session::followUp)
        early.clear()
        shown.said(goal)
        shown.setRunning(true)
        shown.setVoice(session.voice)
        _leaveApp.tryEmit(Unit)
        var result = failed(tr("The session ended unexpectedly.", "세션이 예기치 않게 끝났어요."))
        try {
            result = coroutineScope {
                val watchers = listOf(
                    launch {
                        session.progress.collect { p ->
                            if (p != null) activeAt = SystemClock.elapsedRealtime()
                            _progress.value = p
                        }
                    },
                    // A routine or a chat run needs the same screen: it wins.
                    launch {
                        AppGraph.runner.running.first { it }
                        session.stop()
                    },
                    launch {
                        PhoneUseAccessibilityService.connected.first { !it }
                        session.stop()
                    },
                    launch { endWhenIdle(session) },
                )
                try {
                    withContext(Dispatchers.Default) {
                        session.run(goal)
                    }
                } finally {
                    watchers.forEach { it.cancel() }
                }
            }
        } catch (e: RuntimeException) {
            if (e is CancellationException) throw e
            result = failed(tr("Couldn't start the session: ${e.javaClass.simpleName}", "세션을 시작하지 못했어요: ${e.javaClass.simpleName}"))
        } finally {
            withContext(NonCancellable) {
                live = null
                _progress.value = null
                shown.setRunning(false)
                shown.setVoice(false)
                if (result.outcome == SessionOutcome.FAILED || result.outcome == SessionOutcome.UNKNOWN) shown.notice(result.summary)
            }
        }
        return result
    }

    private suspend fun endWhenIdle(session: GeminiLiveSkydiveSession) {
        while (true) {
            delay(10_000)
            val limit = if (session.voice) IDLE_TALKING_MS else IDLE_MS
            if (SystemClock.elapsedRealtime() - activeAt > limit) return session.stop()
        }
    }

    private fun failed(reason: String) = SessionResult(SessionOutcome.FAILED, reason, 0, emptyList())

    /** Ends the session and closes the bubble ("Delete all data"). */
    suspend fun forget() {
        close()
        chat.stopAndWait()
        fresh = true
    }

    override fun followUp(text: String) {
        if (text.isBlank()) return
        activeAt = SystemClock.elapsedRealtime()
        bubble?.said(text)
        val current = live
        if (current != null) current.followUp(text.trim()) else early += text.trim()
        _leaveApp.tryEmit(Unit)
    }

    /** The bubble's Stop: ends the session, the bubble stays. */
    override fun stop() {
        early.clear()
        chat.markStopped()
        live?.stop()
    }

    private const val MICROPHONE_WAIT_MS = 4_000L
    private const val IDLE_MS = 3 * 60_000L
    private const val IDLE_TALKING_MS = 5 * 60_000L
}
