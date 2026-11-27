package org.dtelecom.rtc

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import livekit.org.webrtc.ScreenCapturerAndroid
import java.util.UUID

/** Holds the user-authorized projection across room transport replacement. */
internal class ScreenShare private constructor(val capture: MediaCapture, private val lease: ProjectionLease) {
    private var closed = false

    fun stopCapture() {
        if (closed) return
        capture.track.setEnabled(false)
        try { capture.enable(false) } finally { lease.close() }
    }

    fun close() {
        if (closed) return
        closed = true
        try { capture.close() } finally { lease.close() }
    }

    companion object {
        suspend fun start(context: Context, resultCode: Int, data: Intent?, stopped: () -> Unit): ScreenShare {
            require(resultCode == Activity.RESULT_OK && data != null) { "Screen capture requires the user's consent." }
            val main = Handler(Looper.getMainLooper())
            val lease = ProjectionLease(context, stopped)
            try {
                lease.start()
                lateinit var capturer: ScreenCapturerAndroid
                val callback = object : MediaProjection.Callback() {
                    override fun onStop() { main.post { lease.systemStop() } }
                    override fun onCapturedContentResize(width: Int, height: Int) {
                        main.post { if (lease.active && width > 0 && height > 0) capturer.changeCaptureFormat(width, height, 15) }
                    }
                }
                capturer = ScreenCapturerAndroid(data, callback)
                val metrics = context.resources.displayMetrics
                val capture = MediaCapture.create(context, MediaEngine.get(context), { capturer },
                    width = metrics.widthPixels.coerceAtLeast(2), height = metrics.heightPixels.coerceAtLeast(2), fps = 15)
                return ScreenShare(capture, lease)
            } catch (failure: Throwable) { lease.close(); throw failure }
        }
    }
}

internal class ProjectionLease(private val context: Context, private val stopped: () -> Unit) {
    val id = UUID.randomUUID().toString()
    val ready = CompletableDeferred<Unit>()
    var active = false
        private set
    private var requestedStop = false

    suspend fun start() {
        check(current == null) { "Another screen capture is active." }
        current = this
        active = true
        val intent = Intent(context, ScreenShareService::class.java).putExtra(EXTRA_OWNER, id)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
        withTimeout(5000) { ready.await() }
    }

    fun systemStop() {
        if (!active || requestedStop) return
        requestedStop = true
        stopped()
    }

    fun close() {
        if (!active) return
        active = false
        if (current === this) {
            current = null
            context.stopService(Intent(context, ScreenShareService::class.java))
        }
    }

    companion object {
        var current: ProjectionLease? = null
            private set
        const val EXTRA_OWNER = "org.dtelecom.rtc.screen.OWNER"
    }
}

/** Started by Room after the system consent activity returns. */
class ScreenShareService : Service() {
    private var owner: ProjectionLease? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val lease = ProjectionLease.current
        if (lease == null || lease.id != intent?.getStringExtra(ProjectionLease.EXTRA_OWNER)) {
            if (lease == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent.action == STOP) { lease.systemStop(); return START_NOT_STICKY }
        owner = lease
        try {
            val manager = getSystemService(NotificationManager::class.java)
            val builder = if (Build.VERSION.SDK_INT >= 26) {
                manager.createNotificationChannel(NotificationChannel(CHANNEL, "Screen sharing", NotificationManager.IMPORTANCE_LOW))
                Notification.Builder(this, CHANNEL)
            } else @Suppress("DEPRECATION") Notification.Builder(this)
            val stop = Intent(this, ScreenShareService::class.java).setAction(STOP).putExtra(ProjectionLease.EXTRA_OWNER, lease.id)
            val action = PendingIntent.getService(this, 0, stop, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val notice = builder.setSmallIcon(android.R.drawable.ic_menu_view).setContentTitle("Sharing your screen")
                .setOngoing(true).addAction(Notification.Action.Builder(null, "Stop sharing", action).build()).build()
            if (Build.VERSION.SDK_INT >= 29) startForeground(0x445453, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
            else startForeground(0x445453, notice)
            lease.ready.complete(Unit)
        } catch (error: Exception) { lease.ready.completeExceptionally(error); stopSelfResult(startId) }
        return START_NOT_STICKY
    }

    override fun onDestroy() { owner?.systemStop(); super.onDestroy() }
    private companion object {
        const val CHANNEL = "org.dtelecom.rtc.screen"
        const val STOP = "org.dtelecom.rtc.screen.STOP"
    }
}
