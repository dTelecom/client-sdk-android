package org.dtelecom.rtc

import livekit.LivekitModels as Model
import livekit.org.webrtc.RtpParameters

enum class RoomVideoCodec { VP8, H264 }
data class VideoPublishOptions(val codec: RoomVideoCodec = RoomVideoCodec.VP8, val simulcast: Boolean = false)

internal data class PublishLayer(val rid: String?, val scale: Double, val bitrate: Int, val fps: Int, val quality: Model.VideoQuality) {
    fun encoding() = RtpParameters.Encoding(rid, true, scale).also { it.maxBitrateBps = bitrate; it.maxFramerate = fps }
    fun descriptor(width: Int, height: Int): Model.VideoLayer = Model.VideoLayer.newBuilder()
        .setWidth((width / scale).toInt()).setHeight((height / scale).toInt()).setBitrate(bitrate).setQuality(quality).build()

    companion object {
        fun forSource(width: Int, height: Int, screen: Boolean, options: VideoPublishOptions): List<PublishLayer> {
            val fps = if (screen) 15 else 30
            val longest = maxOf(width, height)
            val rate = when {
                screen -> if (longest > 1280) 2_500_000 else 1_000_000
                longest > 1280 -> 3_000_000
                longest >= 960 -> 1_700_000
                longest >= 480 -> 300_000
                else -> 120_000
            }
            val full = PublishLayer(null, 1.0, rate, fps, Model.VideoQuality.HIGH)
            if (!options.simulcast || longest < 480) return listOf(full)
            val low = PublishLayer("q", if (screen) 2.0 else (minOf(width,height)/180.0).coerceAtLeast(1.0),
                if (screen) 150_000 else 120_000, fps, Model.VideoQuality.LOW)
            if (screen || longest < 960) return listOf(low, full.copy(rid = "h"))
            val medium = PublishLayer("h", (minOf(width,height)/360.0).coerceAtLeast(1.0), 300_000, fps, Model.VideoQuality.MEDIUM)
            return listOf(low, medium, full.copy(rid = "f"))
        }
    }
}
