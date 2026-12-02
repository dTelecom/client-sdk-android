package org.dtelecom.rtc

import android.media.AudioFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class MediaOptionsTest {
    @Test fun tlsRetryUsesOnlyAdvertisedTlsRelaysAndPreservesTheirCredentials() {
        val tls = "turns:relay.example:443?transport=tcp"
        val otherTls = "TURNS:another.example:443"
        val mixed = MediaIceServer(listOf("stun:stun.example", "turn:relay.example?transport=udp", tls), "one", "secret1")
        val second = MediaIceServer(listOf("turns:another.example:443?TRANSPORT=udp", otherTls), "two", "secret2")
        val expected = listOf(mixed.copy(urls = listOf(tls)), second.copy(urls = listOf(otherTls)))
        assertEquals(expected, listOf(mixed, second).turnTlsServers())
        assertEquals(expected, listOf(mixed, second).turnTlsServers(alreadyRelayOnly = true))
        assertTrue(expected.turnTlsServers(alreadyRelayOnly = true).isEmpty())
        assertEquals(expected, expected.turnTlsServers())
        assertTrue(listOf(MediaIceServer(listOf("turn:relay:443?transport=tcp", "stuns:relay:443"))).turnTlsServers().isEmpty())
    }

    @Test fun nativeAndSignaledSimulcastLayersHaveIdenticalDimensionsAndRates() {
        val layers = PublishLayer.forSource(1280, 720, false, VideoPublishOptions(simulcast = true))
        assertEquals(listOf("q", "h", "f"), layers.map { it.rid })
        assertEquals(listOf(320, 640, 1280), layers.map { it.descriptor(1280, 720).width })
        for (layer in layers) {
            val native = layer.encoding()
            val description = layer.descriptor(1280, 720)
            assertEquals(description.bitrate, native.maxBitrateBps)
            assertEquals(description.height, (720 / requireNotNull(native.scaleResolutionDownBy)).toInt())
        }
        assertEquals(1, PublishLayer.forSource(1280, 720, false, VideoPublishOptions()).size)
        assertEquals(2, PublishLayer.forSource(1280, 720, true, VideoPublishOptions(simulcast = true)).size)
    }

    @Test fun microphoneGainHandlesFormatChangesAndOnlyCompleteWritableFrames() {
        val gain = MicrophoneGain(2f)
        val pcm = ByteBuffer.allocateDirect(10).order(ByteOrder.nativeOrder())
        for (i in 0 until 10 step 2) pcm.putShort(i, 20_000)
        pcm.position(2)
        assertEquals(13L, gain.onBuffer(pcm, AudioFormat.ENCODING_PCM_16BIT, 2, 48000, 6, 13L))
        assertEquals(2, pcm.position())
        assertEquals(listOf(20000,32767,32767,20000,20000), (0 until 10 step 2).map { pcm.getShort(it).toInt() })
        pcm.putShort(2,-600)
        gain.onBuffer(pcm,AudioFormat.ENCODING_PCM_FLOAT,1,44100,2,14)
        assertEquals(-600,pcm.getShort(2).toInt())
        gain.onBuffer(pcm,AudioFormat.ENCODING_PCM_16BIT,1,16000,2,15)
        assertEquals(-1200,pcm.getShort(2).toInt())
    }
}
