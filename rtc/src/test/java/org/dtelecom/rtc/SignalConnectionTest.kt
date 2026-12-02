package org.dtelecom.rtc

import java.util.concurrent.TimeUnit
import livekit.LivekitModels as Model
import livekit.LivekitRtc as Rtc
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SignalConnectionTest {
    @Test fun initialMediaResumeIdentifiesTheFailedPeerConnectionOnlyWhenResuming() {
        val endpoint = SignalEndpoint.ranked("wss://room.example", emptyList()).single()
        for (reason in listOf(Model.ReconnectReason.RR_PUBLISHER_FAILED, Model.ReconnectReason.RR_SUBSCRIBER_FAILED)) {
            for (validate in listOf(true, false)) {
                val url = endpoint.request("token", validate, "PA_original", reason).url
                assertEquals("PA_original", url.queryParameter("sid"))
                assertEquals("1", url.queryParameter("reconnect"))
                assertEquals(reason.number.toString(), url.queryParameter("reconnect_reason"))
            }
            assertNull(endpoint.request("token", reason = reason).url.queryParameter("reconnect_reason"))
        }
        assertNull(endpoint.request("token", resumeSid = "PA_original").url.queryParameter("reconnect_reason"))
    }

    @Test fun canonicalizesOnlyIssuerEndpointsWithoutDowngrade() {
        val endpoints = SignalEndpoint.ranked("HTTPS://FIRST.Example:443/tenant/", listOf(
            "wss://first.example/tenant", "ws://second.example", "https://user@second.example",
            "https://other.example?token=not-an-endpoint", "wss://second.example:443", "https://third.example/base/"
        ))
        assertEquals(listOf("wss://first.example/tenant", "wss://second.example", "wss://third.example/base"), endpoints.map { it.url })
        val upgrade = endpoints.first().request("fixture")
        assertEquals("/tenant/rtc", upgrade.url.encodedPath)
        assertEquals("9", upgrade.url.queryParameter("protocol"))
        assertEquals("1", upgrade.url.queryParameter("adaptive_stream"))
        assertEquals("android", upgrade.url.queryParameter("sdk"))
        assertEquals("Bearer fixture", upgrade.header("Authorization"))
        assertFalse(upgrade.url.toString().contains("fixture"))
        assertEquals("/tenant/rtc/validate", endpoints.first().request("fixture", true).url.encodedPath)
    }

    @Test fun explicitForbiddenDoesNotPermitAnotherEndpoint() = runBlocking {
        endpointServer(403).use { server ->
            val error = failure(server)
            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().contains("403"))
            assertRequests(server, "/rtc")
        }
    }

    @Test fun upgradeFailureChecksValidationBeforePermittingFallback() = runBlocking {
        endpointServer(503, 403).use { server ->
            val error = failure(server)
            assertFalse(error.retryable)
            assertTrue(error.message.orEmpty().contains("403"))
            assertRequests(server, "/rtc", "/rtc/validate")
        }
    }

    @Test fun unavailableUpgradeAndValidationPermitNextEndpoint() = runBlocking {
        endpointServer(503, 503).use { server ->
            assertTrue(failure(server).retryable)
            assertRequests(server, "/rtc", "/rtc/validate")
        }
    }

    @Test fun resumeCarriesTheOriginalParticipantAndLatestCredential() = runBlocking {
        val reply = Rtc.SignalResponse.newBuilder().setReconnect(Rtc.ReconnectResponse.getDefaultInstance()).build()
        MockWebServer().use { server ->
            server.enqueue(websocketReply(reply))
            server.start()
            val endpoint = SignalEndpoint.ranked(server.url("/tenant/").toString(), emptyList()).single()
            val connection = SignalConnection(endpoint, "refreshed-token", "PA_with+slash/")
            try {
                assertTrue(connection.open().hasReconnect())
                val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals("/tenant/rtc", request.requestUrl?.encodedPath)
                assertEquals("1", request.requestUrl?.queryParameter("reconnect"))
                assertEquals("PA_with+slash/", request.requestUrl?.queryParameter("sid"))
                assertEquals("Bearer refreshed-token", request.getHeader("Authorization"))
                assertNull(endpoint.request("initial").url.queryParameter("sid"))
                assertNull(endpoint.request("initial").url.queryParameter("reconnect"))
            } finally { connection.close(graceful = true) }
        }
    }

    @Test fun resumeValidationRetainsSidAndStopsOnDeniedRefreshToken() = runBlocking {
        endpointServer(503, 401).use { server ->
            val endpoint = SignalEndpoint.ranked(server.url("/").toString(), emptyList()).single()
            val connection = SignalConnection(endpoint, "refreshed", "PA_retained")
            try {
                connection.open()
                fail("Expected admission rejection.")
            } catch (error: RoomException) {
                assertFalse(error.retryable)
                assertTrue(error.message.orEmpty().contains("401"))
            } finally { connection.close() }
            for (path in listOf("/rtc", "/rtc/validate")) {
                val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
                assertEquals(path, request.requestUrl?.encodedPath)
                assertEquals("Bearer refreshed", request.getHeader("Authorization"))
                assertEquals("1", request.requestUrl?.queryParameter("reconnect"))
                assertEquals("PA_retained", request.requestUrl?.queryParameter("sid"))
            }
        }
    }

    @Test fun serverLeaveControlsWhetherResumeMayFallBackToANewSession() = runBlocking {
        for (retryable in listOf(false, true)) {
            MockWebServer().use { server ->
                val reply = Rtc.SignalResponse.newBuilder().setLeave(Rtc.LeaveRequest.newBuilder().setCanReconnect(retryable)).build()
                server.enqueue(websocketReply(reply))
                server.start()
                val endpoint = SignalEndpoint.ranked(server.url("/").toString(), emptyList()).single()
                val connection = SignalConnection(endpoint, "fixture", "PA_original")
                try {
                    connection.open()
                    fail("Expected server leave.")
                } catch (error: RoomException) {
                    assertEquals(retryable, error.retryable)
                } finally { connection.close(graceful = true) }
                assertEquals(1, server.requestCount)
            }
        }
    }

    private fun websocketReply(reply: Rtc.SignalResponse) = MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            webSocket.send(reply.toByteArray().toByteString())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
        }
    })

    private fun endpointServer(vararg statuses: Int) = MockWebServer().apply {
        for (status in statuses) enqueue(MockResponse().setResponseCode(status))
        start()
    }

    private fun assertRequests(server: MockWebServer, vararg paths: String) {
        assertEquals(paths.size, server.requestCount)
        for (path in paths) {
            val request = requireNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals(path, request.requestUrl?.encodedPath)
            assertEquals("Bearer fixture", request.getHeader("Authorization"))
        }
    }

    private suspend fun failure(server: MockWebServer): RoomException {
        val endpoint = SignalEndpoint.ranked(server.url("/").toString(), emptyList()).single()
        val signal = SignalConnection(endpoint, "fixture")
        try {
            signal.join()
            throw AssertionError("Expected admission failure.")
        } catch (failure: RoomException) { return failure } finally { signal.close() }
    }
}
