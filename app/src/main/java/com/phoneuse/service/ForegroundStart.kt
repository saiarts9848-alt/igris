package com.phoneuse.service

import android.app.Notification
import android.app.Service
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log

/**
 * startForeground for a service started with startForegroundService. Every such start must reach
 * startForeground, also one that stops at once: a service that stops first crashes the app ("did not then call
 * Service.startForeground"). When the wanted [type] is not allowed ([allowed] false, e.g. no microphone
 * permission, or the system refuses it), the service still goes foreground briefly as a short service (declared
 * next to [type] in the manifest), so it can then stop cleanly.
 */
object ForegroundStart {
    /** True when the service runs in the foreground as [type]; false when the caller should stop it. */
    fun start(service: Service, id: Int, notification: Notification, type: Int, allowed: Boolean = true): Boolean {
        val shortServices = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        // Before Android 14 no type needs a runtime permission at this point: going foreground as [type] is what
        // lets a refused start stop cleanly there.
        if (allowed || !shortServices) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    service.startForeground(id, notification, type)
                } else {
                    service.startForeground(id, notification)
                }
                return allowed
            } catch (e: Exception) {
                Log.w(TAG, "foreground as $type refused: ${e.javaClass.simpleName}")
            }
        }
        if (shortServices) {
            try {
                service.startForeground(id, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
            } catch (e: Exception) {
                Log.w(TAG, "short foreground refused: ${e.javaClass.simpleName}")
            }
        }
        return false
    }

    private const val TAG = "ForegroundStart"
}
