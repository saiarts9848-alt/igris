package com.phoneuse.skydive

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import com.phoneuse.i18n.tr
import com.phoneuse.service.ForegroundStart
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lets the floating bubble use the microphone over other apps. Android allows that only to a service started while
 * the app was on screen, so it runs as long as the bubble floats. It records nothing by itself.
 */
class SkydiveService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            SkydiveRuntime.close()
            stopSelf()
            return START_NOT_STICKY
        }
        // Reaches startForeground on every start, also one that stops right away (stopping first crashes the app);
        // without the microphone it goes foreground briefly as a short service and stops.
        _ready.value = ForegroundStart.start(
            this, NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
            allowed = SkydiveRuntime.hasMicrophone(this),
        )
        // The bubble may have been closed while the service was starting.
        if (!_ready.value || !SkydiveRuntime.open.value) {
            _ready.value = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        _ready.value = false
        super.onDestroy()
    }

    private fun notification(): Notification {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Skydive", NotificationManager.IMPORTANCE_LOW),
        )
        val close = PendingIntent.getService(
            this, 0, Intent(this, SkydiveService::class.java).setAction(ACTION_CLOSE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(com.phoneuse.R.drawable.ic_stat_phoneuse)
            .setContentTitle(tr("Skydive is floating", "Skydive가 떠 있어요"))
            .setContentText(tr("The screen and microphone are sent to Gemini only during a session", "화면과 마이크는 세션 중에만 Gemini로 보내요"))
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, tr("Close", "닫기"), close).build())
            .build()
    }

    companion object {
        private const val CHANNEL = "skydive_lab"
        private const val NOTIFICATION = 7301
        private const val ACTION_CLOSE = "com.phoneuse.skydive.CLOSE"

        private val _ready = MutableStateFlow(false)

        /** The microphone may be used now. */
        val ready: StateFlow<Boolean> = _ready.asStateFlow()

        /** Only while one of our activities is on screen. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, SkydiveService::class.java)) }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, SkydiveService::class.java))
        }
    }
}
