// Adapted from the dTelecom React Native SDK under the Apache License, Version 2.0.
package org.dtelecom.rtc.calls

import android.Manifest
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.json.JSONObject

/** Host declares this foreground service only when opting into system calling. */
class SystemCallService : Service() {
    private var activeId: String? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("callId")
        try {
            if (id != null && SystemCalls.promote(this, id)) {
                activeId = id
            } else if (activeId == null) {
                stopSelf(startId)
            }
        } catch (error: RuntimeException) {
            if (id != null) SystemCalls.reset(this, id)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    internal fun showForegroundNotification(call: JSONObject) {
        val notification = CallNotification.build(this, call, incoming = false)
        if (Build.VERSION.SDK_INT >= 30) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            startForeground(CallNotification.ID, notification, type)
        } else {
            startForeground(CallNotification.ID, notification)
        }
    }

    override fun onDestroy() {
        activeId?.let(SystemCalls::serviceStopped)
        super.onDestroy()
    }
}
