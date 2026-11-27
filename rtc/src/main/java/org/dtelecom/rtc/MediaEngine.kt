package org.dtelecom.rtc

import android.content.Context
import livekit.org.webrtc.DefaultVideoDecoderFactory
import livekit.org.webrtc.DefaultVideoEncoderFactory
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.SimulcastVideoEncoderFactory
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.audio.JavaAudioDeviceModule

/** Sets an optional processor on the captured PCM buffer before WebRTC encodes it.
 * The callback runs on the capture thread. It must finish before returning the timestamp.
 * Pass null to detach the current processor.
 */
object MicrophoneProcessing {
    @Volatile private var processor: JavaAudioDeviceModule.AudioBufferCallback? = null

    @JvmStatic
    fun setProcessor(value: JavaAudioDeviceModule.AudioBufferCallback?) {
        processor = value
    }

    internal val callback = JavaAudioDeviceModule.AudioBufferCallback { buffer, format, channels, rate, bytes, timestamp ->
        processor?.onBuffer(buffer, format, channels, rate, bytes, timestamp) ?: timestamp
    }
}

/** Keep a common EGL/share group and audio device across rooms and reconnects. */
internal class MediaEngine private constructor(context: Context) {
    val egl: EglBase
    val factory: PeerConnectionFactory

    init {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions()
        )
        egl = EglBase.create()
        try {
            val device = JavaAudioDeviceModule.builder(context)
                .setAudioBufferCallback(MicrophoneProcessing.callback)
                .createAudioDeviceModule()
            try {
                val encoders = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
                factory = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(device)
                    .setVideoEncoderFactory(SimulcastVideoEncoderFactory(encoders, encoders))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
                    .createPeerConnectionFactory()
            } finally {
                device.release() // Factory retains its own native reference.
            }
        } catch (e: Throwable) {
            egl.release()
            throw e
        }
    }

    companion object {
        private var shared: MediaEngine? = null
        @Synchronized fun get(context: Context): MediaEngine =
            shared ?: MediaEngine(context.applicationContext).also { shared = it }
    }
}
