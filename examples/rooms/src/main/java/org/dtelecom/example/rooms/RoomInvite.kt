package org.dtelecom.example.rooms

import java.net.URI
import java.net.URLDecoder
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class Admission(val url: String, val token: String, val alternatives: List<String>, val role: String)

internal class RoomInvite(link: String) {
    private val uri = URI(link.trim())
    private val host = uri.host.orEmpty().lowercase()
    private val room: String
    private val hostKey: String?

    init {
        require(uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
            uri.port in setOf(-1, 443) && host in setOf("dtelecom-meet.vercel.app", "dtelecom-live.vercel.app")) {
            "Use a dTelecom Meet or Live invitation."
        }
        require(uri.rawPath == "/prejoin") { "Paste the complete invitation link." }
        room = field(uri.rawQuery, "room").orEmpty()
        require(room.isNotBlank()) { "The invitation has no room name." }
        hostKey = field(uri.rawFragment, "host")?.takeIf(String::isNotEmpty)
    }

    suspend fun join(client: OkHttpClient, name: String): Admission {
        require(name.isNotBlank()) { "Enter your name." }
        val payload = JSONObject().put("room", room).put("identity", name.trim())
        if (hostKey != null) payload.put("hostKey", hostKey)
        val request = Request.Builder().url("https://$host/api/join")
            .post(payload.toString().toRequestBody("application/json".toMediaType())).build()
        val text = suspendCancellableCoroutine<String> { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { continuation.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            if (!it.isSuccessful) throw IOException("Could not join (HTTP ${it.code}).")
                            continuation.resume(it.body?.string() ?: throw IOException("Empty admission response."))
                        }
                    } catch (error: IOException) { continuation.resumeWithException(error) }
                }
            })
        }
        val result = JSONObject(text)
        val role = result.getString("role")
        val publicRole = if (host == "dtelecom-meet.vercel.app") "guest" else "viewer"
        require(role == "host" || (role == publicRole && hostKey == null)) { "The invitation role was rejected." }
        val token = result.getString("token")
        require(token.isNotBlank()) { "The issuer returned an empty token." }
        val url = result.getString("wsUrl")
        val alternatives = result.optJSONArray("fallbackUrls")
        val fallbacks = alternatives?.let { list -> List(list.length(), list::getString) }.orEmpty()
        require((listOf(url) + fallbacks).all {
            val endpoint = URI(it)
            endpoint.scheme == "wss" && !endpoint.host.isNullOrEmpty() && endpoint.rawUserInfo == null
        }) { "The issuer returned an invalid room endpoint." }
        return Admission(url, token, fallbacks, role)
    }

    private fun field(query: String?, name: String): String? {
        for (part in query.orEmpty().split('&')) {
            if (URLDecoder.decode(part.substringBefore('='), "UTF-8") == name) {
                return URLDecoder.decode(part.substringAfter('=', ""), "UTF-8")
            }
        }
        return null
    }
}
