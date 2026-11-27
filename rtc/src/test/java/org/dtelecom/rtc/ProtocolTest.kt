package org.dtelecom.rtc

import livekit.LivekitModels
import org.junit.Assert.*
import org.junit.Test

class ProtocolTest {
    @Test fun readsForkFieldsAndPreservesWireBytes() {
        val roomBytes = byteArrayOf(0x5a, 0x04, 0x72, 0x6f, 0x6f, 0x6d)
        val room = LivekitModels.Room.parseFrom(roomBytes)
        assertEquals("room", room.key)
        assertArrayEquals(roomBytes, room.toByteArray())
        val member = LivekitModels.ParticipantInfo.parseFrom(byteArrayOf(0x70, 1, 0x78, 42))
        assertTrue(member.relayed)
        assertEquals(42, member.rttMs)
    }

    @Test fun decodesAttributedReliableBroadcast() {
        val bytes = byteArrayOf(0x12, 0x0b, 0x0a, 2, 0x50, 0x41, 0x12, 2, 0x68, 0x69, 0x22, 1, 0x74)
        val packet = LivekitModels.DataPacket.parseFrom(bytes)
        assertEquals(LivekitModels.DataPacket.Kind.RELIABLE, packet.kind)
        assertEquals("PA", packet.user.participantSid)
        assertEquals("t", packet.user.topic)
        assertEquals("hi", packet.user.payload.toStringUtf8())
        assertEquals(0, packet.user.destinationSidsCount)
        assertArrayEquals(bytes, packet.toByteArray())
    }
}
