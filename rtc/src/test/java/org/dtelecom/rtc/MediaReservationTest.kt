package org.dtelecom.rtc

import org.junit.Assert.*
import org.junit.Test

class MediaReservationTest {
    private fun offer(publication: String, extra: String = "") = listOf("v=0","a=group:BUNDLE 0 1",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111","a=mid:0","a=sendonly","a=msid:PA|$publication receiver-a",
        "m=video 0 UDP/TLS/RTP/SAVPF 96","a=bundle-only","a=mid:1","a=sendonly", extra).joinToString("\r\n")

    @Test fun reserveBeforeActivationAndRebindOnlyReplacedMicrophone() {
        val first = requireNotNull(reserveEncryptedReceivers(offer("TR_1"),emptyMap()))
        assertEquals(setOf("0","1"),first.pending.keys)
        assertEquals(2,first.sdp.lines().count { it == "a=inactive" })
        assertNull(reserveEncryptedReceivers(offer("TR_1"),first.pending))
        val second = requireNotNull(reserveEncryptedReceivers(offer("TR_2"),first.pending))
        assertEquals(setOf("0"),second.pending.keys)
        assertEquals("PA|TR_2", second.pending.getValue("0").publication)
        assertTrue(second.sdp.contains("a=mid:1\r\na=sendonly"))
    }

    @Test fun rejectAmbiguousIdentifiersAndDirections() {
        for (sdp in listOf(offer("TR_1").replace("a=mid:1","a=mid:0"),
            offer("TR_1").replace("a=msid:", "a=recvonly\r\na=msid:"),
            offer("TR_1").replace("a=msid:", "a=msid:PA|OTHER id\r\na=msid:"))) {
            assertThrows(IllegalArgumentException::class.java) { reserveEncryptedReceivers(sdp, emptyMap()) }
        }
    }
}
