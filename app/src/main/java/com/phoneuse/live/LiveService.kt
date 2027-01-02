package com.phoneuse.live

import android.Manifest
import android.app.*
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.PowerManager
import android.widget.Toast
import com.phoneuse.R
import com.phoneuse.app.AppGraph
import com.phoneuse.app.AuthMode
import com.phoneuse.i18n.tr
import com.phoneuse.service.ForegroundStart
import com.phoneuse.service.PhoneUseAccessibilityService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.collectLatest

/** Only started from the visible app after the sharing prompt. No automatic resume. */
class LiveService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            job?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }
        // Every start (this one came through startForegroundService) must reach startForeground first, also one
        // that stops right away: stopping before it crashes the app.
        val mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val foreground = ForegroundStart.start(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE, allowed = mic)
        if (job != null) return START_NOT_STICKY
        if (!foreground) {
            toast(if (mic) tr("Live couldn't start", "Live를 시작하지 못했어요") else tr("Allow microphone access for Live", "Live에 마이크 권한이 필요해요"))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val panel = LivePanel(intent?.getBooleanExtra(CONTROL, false) == true)
        val live = scope.launch(start = CoroutineStart.LAZY) {
            try {
                session(panel)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                toast(tr("Live ended. Check your Gemini key, model access, network and mic.",
                    "Live가 종료됐어요. Gemini 키, 모델 사용 권한, 네트워크와 마이크를 확인해 주세요."))
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        if (!AppGraph.runner.claimLive(live)) {
            live.cancel()
            toast(tr("Already running", "이미 실행 중이에요"))
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            job = live
            live.start()
        }
        return START_NOT_STICKY
    }

    private suspend fun session(panel: LivePanel) = coroutineScope {
        val access = checkNotNull(PhoneUseAccessibilityService.instance)
        val overlay = checkNotNull(access.overlay)
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        fun available() = power.isInteractive && !keyguard.isKeyguardLocked &&
            access === PhoneUseAccessibilityService.instance && overlay === access.overlay && !overlay.isClosed
        check(available() && access.isConnectionLive())
        overlay.showLive(panel) { job?.cancel() }
        var screenOffStopJob: Job? = null
        val screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOffStopJob?.cancel()
                        screenOffStopJob = launch {
                            delay(SCREEN_OFF_STOP_MS)
                            job?.cancel()
                        }
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        screenOffStopJob?.cancel()
                        screenOffStopJob = null
                    }
                }
            }
        }
        registerReceiver(
            screenReceiver,
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            },
        )
        try {
            val settings = AppGraph.settings
            val keys = settings.geminiKeys()
            check(keys.isNotEmpty())
            val liveModel = settings.liveModel.first()
            val voiceName = settings.geminiVoiceName.first()
            val primaryKey = keys.first()
            launch {
                while (access === PhoneUseAccessibilityService.instance && overlay === access.overlay && !overlay.isClosed) delay(200)
                job?.cancel()
            }
            launch {
                settings.providerKey(AuthMode.GEMINI).first { it != primaryKey }
                job?.cancel()
            }
            val screen = LiveScreen(
                device = access.controller,
                panel = panel,
                unlocked = ::available,
                covered = { withContext(Dispatchers.Main.immediate) { overlay.isInDock(it.x, it.y) } },
                confirmEachStep = false,
                onRunTask = { task -> AppGraph.runner.send(null, task, com.phoneuse.app.Source.APP) },
                isTaskRunning = { AppGraph.runner.running.value },
            )
            val audio = LiveAudio()
            withContext(Dispatchers.Default) {
                var lastError: Exception? = null
                for (key in keys) {
                    try {
                        connectLive(
                            AppGraph.http,
                            key,
                            panel.control,
                            object : LivePeer {
                                override suspend fun stream(send: (String) -> Unit) = coroutineScope {
                                    launch {
                                        panel.mic.collectLatest { enabled ->
                                            if (enabled) audio.record { send(LiveProtocol.media(it, false)) }
                                            else send(LiveProtocol.AUDIO_END)
                                        }
                                    }
                                    launch {
                                        for (text in panel.instructions) send(LiveProtocol.text(text))
                                    }
                                    launch { audio.playback() }
                                    while (isActive) {
                                        screen.frame { send(LiveProtocol.media(it, true)) }
                                        delay(400)
                                    }
                                }
                                override fun play(pcm: ByteArray) = audio.enqueue(pcm)
                                override fun interrupt() {
                                    audio.interrupt()
                                    panel.pointer.value = null
                                }
                                override fun onTurnBoundary(interrupted: Boolean, turnComplete: Boolean, generationComplete: Boolean) {
                                    audio.onServerTurnBoundary(interrupted, turnComplete, generationComplete)
                                    if (interrupted) panel.pointer.value = null
                                }
                                override suspend fun perform(call: LiveCall) = screen.perform(call)
                            },
                            model = liveModel,
                            voiceName = voiceName,
                        )
                        lastError = null
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                lastError?.let { throw it }
            }
        } finally {
            screenOffStopJob?.cancel()
            runCatching { unregisterReceiver(screenReceiver) }
            overlay.hideLive()
        }
    }

    private fun notification(): Notification {
        val channel = "gemini_live"
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(channel, "Gemini Live", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 0, Intent(this, LiveService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, channel)
            .setSmallIcon(R.drawable.ic_stat_phoneuse)
            .setContentTitle("Gemini Live")
            .setContentText(tr("Sharing microphone and screen", "마이크와 화면 공유 중"))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, tr("Stop", "종료"), stop).build())
            .build()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    override fun onTaskRemoved(rootIntent: Intent?) { job?.cancel() }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CONTROL = "control"
        private const val STOP = "com.phoneuse.live.STOP"
        private const val NOTIFICATION_ID = 0x5012
        private const val SCREEN_OFF_STOP_MS = 30_000L
    }
}
