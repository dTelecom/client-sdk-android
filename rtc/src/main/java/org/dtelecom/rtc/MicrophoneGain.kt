package org.dtelecom.rtc

import android.media.AudioFormat
import livekit.org.webrtc.audio.JavaAudioDeviceModule
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/** Example capture processor. Applies linear gain to signed 16-bit PCM samples on the capture thread. */
class MicrophoneGain(private val gain: Float) : JavaAudioDeviceModule.AudioBufferCallback {
    init { require(gain.isFinite() && gain >= 0f) }

    override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channels: Int, sampleRate: Int, bytes: Int, timestamp: Long): Long {
        if (audioFormat != AudioFormat.ENCODING_PCM_16BIT || channels <= 0 || sampleRate <= 0) return timestamp
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        val frameBytes = 2 * channels
        val count = minOf(bytes, pcm.remaining()).coerceAtLeast(0)
        val end = pcm.position() + count - count % frameBytes
        for (i in pcm.position() until end step 2) {
            val value = (pcm.getShort(i) * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            pcm.putShort(i, value.toShort())
        }
        return timestamp
    }
}
