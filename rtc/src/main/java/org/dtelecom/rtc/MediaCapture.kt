package org.dtelecom.rtc

import android.content.Context
import kotlinx.coroutines.suspendCancellableCoroutine
import livekit.org.webrtc.Camera1Enumerator
import livekit.org.webrtc.Camera2Enumerator
import livekit.org.webrtc.CameraEnumerator
import livekit.org.webrtc.CameraVideoCapturer
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoSource
import livekit.org.webrtc.VideoTrack
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class MediaCapture private constructor(
    val track: VideoTrack,
    private val source: VideoSource,
    private val capturer: VideoCapturer,
    private val helper: SurfaceTextureHelper,
    var frontFacing: Boolean,
    val width: Int, val height: Int, val fps: Int
) {
    private var running = false

    fun enable(enabled: Boolean) {
        if (running == enabled) return
        if (enabled) capturer.startCapture(width, height, fps) else capturer.stopCapture()
        running = enabled
    }

    suspend fun switchCamera() {
        val camera = capturer as? CameraVideoCapturer ?: error("The current source cannot switch cameras.")
        suspendCancellableCoroutine<Unit> { result ->
            camera.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                override fun onCameraSwitchDone(frontFacing: Boolean) { this@MediaCapture.frontFacing = frontFacing; result.resume(Unit) }
                override fun onCameraSwitchError(error: String) { result.resumeWithException(IllegalStateException(error)) }
            })
        }
    }

    fun close() {
        try { enable(false) } finally {
            capturer.dispose()
            track.dispose()
            source.dispose()
            helper.dispose()
        }
    }

    companion object {
        const val WIDTH = 1280
        const val HEIGHT = 720
        private const val FPS = 30

        fun create(context: Context, engine: MediaEngine, provider: ((Context) -> VideoCapturer)?, preferFront: Boolean = true,
                   width: Int = WIDTH, height: Int = HEIGHT, fps: Int = FPS, startEnabled: Boolean = true): MediaCapture {
            val (capturer, front) = provider?.let { it(context) to preferFront } ?: defaultCamera(context, preferFront)
            var source: VideoSource? = null
            var texture: SurfaceTextureHelper? = null
            var track: VideoTrack? = null
            try {
                source = engine.factory.createVideoSource(capturer.isScreencast)
                texture = checkNotNull(SurfaceTextureHelper.create(if (capturer.isScreencast) "dTelecom Screen" else "dTelecom Camera", engine.egl.eglBaseContext)) {
                    "Could not initialize the camera texture."
                }
                capturer.initialize(texture, context, source.capturerObserver)
                track = engine.factory.createVideoTrack(UUID.randomUUID().toString(), source)
                return MediaCapture(track, source, capturer, texture, front, width, height, fps).also { it.enable(startEnabled) }
            } catch (e: Throwable) {
                capturer.dispose()
                track?.dispose()
                source?.dispose()
                texture?.dispose()
                throw e
            }
        }

        private fun defaultCamera(context: Context, preferFront: Boolean): Pair<VideoCapturer, Boolean> {
            val cameras: CameraEnumerator = if (Camera2Enumerator.isSupported(context)) {
                Camera2Enumerator(context)
            } else {
                Camera1Enumerator(true)
            }
            val names = cameras.deviceNames.sortedByDescending { cameras.isFrontFacing(it) == preferFront }
            return names.firstNotNullOfOrNull { name -> cameras.createCapturer(name, null)?.let { it to cameras.isFrontFacing(name) } }
                ?: error("No camera is available.")
        }
    }
}

/** A standalone camera preview. Close it before publishing the camera from a room. */
class CameraPreview private constructor(private val capture: MediaCapture, private val engine: MediaEngine) : AutoCloseable {
    private var view: RoomVideoView? = null
    private var closed = false
    val frontFacing: Boolean get() = capture.frontFacing
    fun bind(view: RoomVideoView, mirror: Boolean = true, fill: Boolean = false) {
        check(!closed)
        if (this.view !== view) this.view?.clear()
        this.view = view
        view.preview(capture.track, engine.egl.eglBaseContext, mirror, fill)
    }

    suspend fun switchCamera() { check(!closed); capture.switchCamera() }

    override fun close() {
        if (closed) return
        closed = true
        view?.clear()
        view = null
        capture.close()
    }

    companion object {
        fun start(context: Context): CameraPreview {
            check(context.checkSelfPermission(android.Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                "Grant camera permission before starting the preview."
            }
            val engine = MediaEngine.get(context)
            return CameraPreview(MediaCapture.create(context.applicationContext, engine, null), engine)
        }
    }
}
