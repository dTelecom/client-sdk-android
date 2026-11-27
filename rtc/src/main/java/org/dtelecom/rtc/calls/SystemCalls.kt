// Adapted from the dTelecom React Native SDK under the Apache License, Version 2.0.
package org.dtelecom.rtc.calls

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.dtelecom.rtc.RoomAudioSession
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/** Optional host entry point. Call from the main application process. */
object SystemCalls {
    internal val listeners = CopyOnWriteArraySet<() -> Unit>()
    private val main = Handler(Looper.getMainLooper())
    private var foregroundCallId: String? = null
    private var callAudio: AutoCloseable? = null
    private var audioCallId: String? = null

    /** Notification intents can arrive after a remote cancellation on another thread. */
    @Synchronized internal fun answerFromNotification(context: Context, id: String): Boolean {
        val current = state(context) ?: return false
        if (current.optString("id") != id || current.optString("phase") != "ringing") return false
        return try {
            answer(context, UUID.fromString(id))
            true
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    @Synchronized internal fun applyNotificationAction(context: Context, id: String, command: String?) {
        val call = state(context) ?: return
        if (call.optString("id") != id) return
        when (command) {
            "end" -> end(context, UUID.fromString(id))
            "decline" -> decline(context, id)
            "mute", "unmute" -> if (call.optString("phase") != "ringing") {
                setMuted(context, UUID.fromString(id), command == "mute")
            }
        }
    }

    /** Current call state persisted in the host application process. */
    @JvmStatic fun currentCall(context: Context): SystemCall? = state(context)?.let { call ->
        val phase = when (call.getString("phase")) {
            "ringing" -> CallPhase.RINGING
            "dialing" -> CallPhase.DIALING
            else -> CallPhase.ACTIVE
        }
        SystemCall(UUID.fromString(call.getString("id")), call.getString("name"), call.getBoolean("video"),
            phase, call.getBoolean("muted"))
    }

    /**
     * Reapply the foreground service after the host validates a restored call or receives microphone permission.
     * Invoke from a visible activity. The call ID and its action queue are preserved.
     */
    @JvmStatic @Synchronized fun resumeOngoing(context: Context, id: UUID) {
        val call = requireCall(context, id.toString())
        check(call.getString("phase") != "ringing") { "Answer the incoming call first" }
        startService(context, id.toString())
    }

    /** UUID of the current ringing, dialing or accepted call. */
    @JvmStatic fun currentCallId(context: Context): UUID? =
        state(context)?.getString("id")?.let(UUID::fromString)

    /** Actions stay here, in order, until the host acknowledges the head. */
    @JvmStatic @Synchronized fun pendingActions(context: Context): List<CallAction> {
        val items = pending(context)
        return List(items.length()) { i ->
            val item = items.getJSONObject(i)
            CallAction(UUID.fromString(item.getString("id")), UUID.fromString(item.getString("callId")),
                CallActionType.valueOf(item.getString("action")), item.takeIf { it.has("muted") }?.getBoolean("muted"))
        }
    }

    /** Observe persisted work, including actions received before collection began. */
    @JvmStatic fun actions(context: Context): Flow<List<CallAction>> {
        val app = context.applicationContext
        return callbackFlow {
            val changed: () -> Unit = { trySend(pendingActions(app)); Unit }
            listeners.add(changed)
            changed()
            awaitClose { listeners.remove(changed) }
        }.conflate().distinctUntilChanged()
    }

    private fun prefs(context: Context) = context.getSharedPreferences("org.dtelecom.rtc.android.calls.v1", Context.MODE_PRIVATE)
    private fun array(context: Context, key: String) = JSONArray(prefs(context).getString(key, "[]"))

    @Synchronized
    internal fun state(context: Context): JSONObject? =
        prefs(context).getString("call", null)?.let(::JSONObject)

    @Synchronized
    internal fun pending(context: Context): JSONArray = array(context, "actions")

    @Synchronized
    @JvmStatic fun acknowledge(context: Context, id: UUID) {
        val actions = pending(context)
        if (actions.optJSONObject(0)?.optString("id") == id.toString()) {
            actions.remove(0)
            check(prefs(context).edit().putString("actions", actions.toString()).commit())
            main.post { listeners.forEach { it() } }
        }
    }

    private fun transition(context: Context, id: String, call: JSONObject?, action: CallActionType, muted: Boolean? = null) {
        val event = JSONObject().put("id", UUID.randomUUID().toString()).put("callId", id).put("action", action.name)
        if (muted != null) event.put("muted", muted)
        val edit = prefs(context).edit().putString("actions", pending(context).put(event).toString())
        if (call == null) {
            edit.remove("call")
            rememberEnd(context, id, edit)
        } else edit.putString("call", call.toString())
        check(edit.commit()) { "Could not store the system call action" }
        main.post { listeners.forEach { it() } }
    }

    private fun rememberEnd(context: Context, id: String, edit: android.content.SharedPreferences.Editor) {
        val ended = array(context, "ended")
        if ((0 until ended.length()).none { ended.getString(it) == id }) ended.put(id)
        while (ended.length() > 128) ended.remove(0)
        edit.putString("ended", ended.toString())
    }

    private fun begin(context: Context, id: UUID, name: String, video: Boolean, incoming: Boolean) {
        val key = id.toString()
        val prior = state(context)
        if (prior?.getString("id") == key) return
        val ended = array(context, "ended")
        if ((0 until ended.length()).any { ended.getString(it) == key }) return
        check(prior == null) { "Another call is active" }
        require(name.isNotBlank()) { "Provide a display name for this call" }
        val pm = context.packageManager
        check(pm.resolveService(Intent(context, SystemCallService::class.java), 0) != null) { "Declare the system call service in your manifest" }
        check(runCatching { pm.getActivityInfo(android.content.ComponentName(context, SystemCallActivity::class.java), 0) }.isSuccess &&
            runCatching { pm.getReceiverInfo(android.content.ComponentName(context, SystemCallReceiver::class.java), 0) }.isSuccess) {
            "Declare the system call activity and receiver in your manifest"
        }
        val call = JSONObject().put("id", key).put("name", name).put("video", video)
            .put("phase", if (incoming) "ringing" else "dialing").put("muted", false)
        if (incoming) CallNotification.requireIncomingPermission(context)
        transition(context, key, call, if (incoming) CallActionType.INCOMING else CallActionType.OUTGOING)
        try {
            if (incoming) CallNotification.showIncoming(context, call)
            else startService(context, key)
        } catch (error: RuntimeException) {
            finish(context, key, CallActionType.RESET)
            throw error
        }
    }

    @JvmStatic @Synchronized
    fun reportIncoming(context: Context, id: UUID, displayName: String, video: Boolean) =
        begin(context, id, displayName, video, true)

    @Synchronized
    @JvmStatic fun startOutgoing(context: Context, id: UUID, displayName: String, video: Boolean) =
        begin(context, id, displayName, video, false)

    private fun startService(context: Context, id: String) {
        val intent = Intent(context, SystemCallService::class.java).putExtra("callId", id)
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent) else context.startService(intent)
    }

    @Synchronized
    @JvmStatic fun answer(context: Context, callId: UUID) {
        val id = callId.toString()
        val call = requireCall(context, id)
        if (call.getString("phase") == "active") return
        require(call.getString("phase") == "ringing") { "Only a ringing call can be answered" }
        call.put("phase", "active")
        transition(context, id, call, CallActionType.ANSWER)
        try {
            startService(context, id)
        } catch (error: RuntimeException) {
            finish(context, id, CallActionType.RESET)
            throw error
        }
    }

    @Synchronized
    @JvmStatic fun connected(context: Context, callId: UUID) {
        val id = callId.toString()
        val call = requireCall(context, id)
        if (call.getString("phase") == "active") return
        require(call.getString("phase") == "dialing") { "Answer the incoming call first" }
        call.put("phase", "active")
        transition(context, id, call, CallActionType.CONNECTED)
        if (foregroundCallId == id) CallNotification.updateOngoing(context, call)
    }

    @Synchronized
    @JvmStatic fun setMuted(context: Context, callId: UUID, muted: Boolean) {
        val id = callId.toString()
        val call = requireCall(context, id)
        require(call.getString("phase") != "ringing") { "Answer the call first" }
        if (call.getBoolean("muted") == muted) return
        call.put("muted", muted)
        transition(context, id, call, CallActionType.MUTE, muted)
        if (foregroundCallId == id) CallNotification.updateOngoing(context, call)
    }

    private fun requireCall(context: Context, id: String) =
        requireNotNull(state(context)?.takeIf { it.getString("id") == id }) { "Unknown call" }

    @Synchronized
    private fun finish(context: Context, id: String, reason: CallActionType) {
        if (state(context)?.getString("id") != id) {
            if (reason == CallActionType.REMOTE_END) {
                val edit = prefs(context).edit()
                rememberEnd(context, id, edit)
                check(edit.commit())
            }
            return
        }
        transition(context, id, null, reason)
        if (foregroundCallId == id) foregroundCallId = null
        context.getSystemService(NotificationManager::class.java).cancel(CallNotification.ID)
        context.stopService(Intent(context, SystemCallService::class.java))
        main.post { releaseAudio(id) }
    }

    @JvmStatic @Synchronized
    fun reportRemoteEnd(context: Context, id: UUID) = finish(context, id.toString(), CallActionType.REMOTE_END)

    @JvmStatic @Synchronized fun end(context: Context, id: UUID) = finish(context, id.toString(), CallActionType.END)

    @Synchronized internal fun decline(context: Context, id: String) {
        if (state(context)?.optString("phase") == "ringing") finish(context, id, CallActionType.DECLINE)
    }
    @Synchronized internal fun reset(context: Context, id: String) = finish(context, id, CallActionType.RESET)

    /** Serialize promotion with connected/mute changes so the first notification contains the latest state. */
    @Synchronized internal fun promote(service: SystemCallService, id: String): Boolean {
        val call = state(service) ?: return false
        if (call.getString("id") != id || call.getString("phase") == "ringing") return false
        service.showForegroundNotification(call)
        foregroundCallId = id
        acquireAudio(service, id)
        return true
    }

    @Synchronized internal fun serviceStopped(id: String) {
        if (foregroundCallId == id) foregroundCallId = null
        releaseAudio(id)
    }

    private fun acquireAudio(context: Context, id: String) {
        if (audioCallId == id) return
        audioCallId?.let(::releaseAudio)
        audioCallId = id
        var previouslyFocused: Boolean? = null
        try {
            callAudio = RoomAudioSession.acquireCall(context) { focused ->
                synchronized(this) {
                    val call = state(context)
                    if (audioCallId == id && call?.optString("id") == id && focused != previouslyFocused) {
                        previouslyFocused = focused
                        transition(context, id, call, if (focused) CallActionType.AUDIO_ACTIVATED else CallActionType.AUDIO_DEACTIVATED)
                    }
                }
            }
        } catch (error: RuntimeException) {
            audioCallId = null
            throw error
        }
    }

    private fun releaseAudio(id: String) {
        if (audioCallId != id) return
        audioCallId = null
        callAudio?.close()
        callAudio = null
    }
}

data class CallAction(val id: UUID, val callId: UUID, val type: CallActionType, val muted: Boolean?)

enum class CallActionType {
    INCOMING, OUTGOING, ANSWER, CONNECTED, DECLINE, END, REMOTE_END, MUTE, RESET, AUDIO_ACTIVATED, AUDIO_DEACTIVATED
}

data class SystemCall(val id: UUID, val displayName: String, val video: Boolean, val phase: CallPhase, val muted: Boolean)
enum class CallPhase { RINGING, DIALING, ACTIVE }
