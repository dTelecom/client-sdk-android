package org.dtelecom.rtc

import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import livekit.LivekitModels as Model
import livekit.LivekitRtc as Rtc
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString

/** Admission, signaling or transport failed. The message never includes a room credential. */
class RoomException internal constructor(message: String, internal val retryable: Boolean = false) : IOException(message)

internal fun unavailable() = RoomException("The room endpoint is unavailable.", retryable = true)
internal fun disconnected() = RoomException("The room is disconnected.")

internal class SignalEndpoint private constructor(private val base: HttpUrl) {
    val url = base.toString().replaceFirst("http", "ws").trimEnd('/')
    val secure = base.isHttps

    fun request(token: String, validate: Boolean = false, resumeSid: String? = null, reason: Model.ReconnectReason? = null): Request {
        val path = base.encodedPath.trimEnd('/') + if (validate) "/rtc/validate" else "/rtc"
        val target = base.newBuilder().encodedPath(path)
            .addQueryParameter("sdk", "android").addQueryParameter("protocol", "9")
            .addQueryParameter("version", "1.0.1").addQueryParameter("os", "Android")
            .addQueryParameter("auto_subscribe", "1").addQueryParameter("adaptive_stream", "1")
        if (resumeSid != null) {
            target.addQueryParameter("reconnect", "1").addQueryParameter("sid", resumeSid)
            reason?.let { target.addQueryParameter("reconnect_reason", it.number.toString()) }
        }
        return Request.Builder().url(target.build()).header("Authorization", "Bearer " + token).build()
    }

    companion object {
        private fun parse(raw: String): SignalEndpoint? {
            val uri = try { URI(raw) } catch (_: Exception) { return null }
            if (uri.rawAuthority.isNullOrEmpty() || uri.rawUserInfo != null ||
                uri.rawAuthority.contains('@') || uri.rawQuery != null || uri.rawFragment != null) return null
            val scheme = when (uri.scheme?.lowercase()) {
                "wss", "https" -> "https"
                "ws", "http" -> "http"
                else -> return null
            }
            return (scheme + raw.substring(raw.indexOf(':'))).toHttpUrlOrNull()?.let(::SignalEndpoint)
        }

        fun ranked(primary: String, alternatives: List<String>): List<SignalEndpoint> {
            val first = parse(primary) ?: throw RoomException("Invalid signaling endpoint.")
            return (listOf(first) + alternatives.mapNotNull(::parse).filter { !first.secure || it.secure })
                .distinctBy { it.url }
        }
    }
}

internal class SignalConnection(
    private val endpoint: SignalEndpoint, private val token: String,
    private val resumeSid: String? = null, private val reason: Model.ReconnectReason? = null
) {
    private val frames = Channel<Rtc.SignalResponse>(256)
    private var socket: WebSocket? = null
    private var validation: Call? = null
    private var closed = false

    private val listener = object : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val response = try {
                Rtc.SignalResponse.parseFrom(bytes.toByteArray())
            } catch (_: com.google.protobuf.InvalidProtocolBufferException) {
                frames.close(RoomException("Invalid signaling frame."))
                webSocket.cancel()
                return
            }
            if (!frames.trySend(response).isSuccess) {
                frames.close(RoomException("The signaling receiver could not keep up."))
                webSocket.cancel()
            }
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            frames.close(RoomException("Expected a binary signaling frame."))
            webSocket.cancel()
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, null)
            frames.close(unavailable())
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val status = response?.code
            response?.close()
            frames.close(if (status != null && status in 300..499) rejection(status) else unavailable())
        }
    }

    suspend fun open(): Rtc.SignalResponse {
        check(!closed && socket == null)
        socket = client.newWebSocket(endpoint.request(token, resumeSid = resumeSid, reason = reason), listener)
        val first = try {
            withTimeoutOrNull(5_000) { receive() } ?: throw unavailable()
        } catch (error: RoomException) {
            if (!error.retryable || closed) throw error
            val status = validate()
            if (status != null && status != 200 && status < 500) throw rejection(status)
            throw error
        }
        if (first.hasLeave()) throw RoomException("The server refused this session (${first.leave.reason}).", first.leave.canReconnect)
        return first
    }

    suspend fun join(): Rtc.JoinResponse {
        val first = open()
        if (!first.hasJoin() || first.join.participant.sid.isEmpty()) throw RoomException("Invalid signaling join response.")
        return first.join
    }

    private suspend fun validate(): Int? {
        val call = client.newCall(endpoint.request(token, validate = true, resumeSid = resumeSid, reason = reason))
        validation = call
        return try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        response.use { continuation.resume(it.code) }
                    }
                    override fun onFailure(call: Call, e: IOException) = continuation.resume(null)
                })
            }
        } finally { validation = null }
    }

    suspend fun receive(): Rtc.SignalResponse = frames.receive()

    fun send(value: Rtc.SignalRequest.Builder) {
        if (closed || socket?.send(value.build().toByteArray().toByteString()) != true) throw unavailable()
    }

    fun close(graceful: Boolean = false) {
        closed = true
        validation?.cancel()
        frames.close(disconnected())
        if (!(graceful && socket?.close(1000, null) == true)) socket?.cancel()
    }

    companion object {
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).connectTimeout(5, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS).build()
        private fun rejection(status: Int) = RoomException("Room admission failed (HTTP $status).")
    }
}
