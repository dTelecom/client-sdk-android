package org.dtelecom.example.rooms

import android.view.View
import androidx.test.core.app.ActivityScenario
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomsSmokeTest {
    @Test
    fun opensTheJoinForm() {
        ActivityScenario.launch(RoomsActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val views = ArrayList<View>()
                activity.window.decorView.findViewsWithText(views, "Join room", View.FIND_VIEWS_WITH_TEXT)
                assertTrue(views.any { it.isShown })
            }
        }
    }

    @Test
    fun routesInvitesToTheirIssuerAndForwardsHostKeyOnlyForTheSignedInvite() = runBlocking {
        for ((origin, role) in listOf("dtelecom-meet.vercel.app" to "guest", "dtelecom-live.vercel.app" to "host")) {
            val fragment = if (role == "host") "#host=test%2Bkey" else ""
            val invite = RoomInvite("https://$origin/prejoin?room=demo%20room$fragment")
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("https://$origin/api/join", request.url.toString())
                val bytes = Buffer()
                requireNotNull(request.body).writeTo(bytes)
                val body = JSONObject(bytes.readUtf8())
                assertEquals("demo room", body.getString("room"))
                assertEquals("Guest", body.getString("identity"))
                if (role == "host") assertEquals("test+key", body.getString("hostKey"))
                else assertFalse(body.has("hostKey"))
                val reply = """{"role":"$role","token":"fixture","wsUrl":"wss://one.invalid","fallbackUrls":["wss://two.invalid"]}"""
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(reply.toResponseBody("application/json".toMediaType())).build()
            }.build()
            try {
                val admission = invite.join(client, "Guest")
                assertEquals(role, admission.role)
                assertEquals(listOf("wss://two.invalid"), admission.alternatives)
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }
    }

    @Test
    fun rejectsAnUnrecognizedIssuer() {
        assertThrows(IllegalArgumentException::class.java) {
            RoomInvite("https://other.invalid/prejoin?room=test")
        }
    }
}
