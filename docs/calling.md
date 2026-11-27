# Incoming and outgoing calls on Android

Use `org.dtelecom.rtc.calls.SystemCalls` when your app needs incoming call notifications, answer and decline actions, or an ongoing foreground call. The SDK supports one system call per app process. Each call uses an ordinary dTelecom room. Your app supplies invitation delivery, credentials and the room lifecycle.

## Configure the host

Add these permissions and components to the **app manifest** to enable system calling. The components run in the application's default process. Use the same process for your push handler and room integration.

```xml
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK" />
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE" />
<uses-permission android:name="android.permission.RECORD_AUDIO" />

<application>
    <activity android:name="org.dtelecom.rtc.calls.SystemCallActivity"
        android:exported="false" android:excludeFromRecents="true" android:taskAffinity="" />
    <receiver android:name="org.dtelecom.rtc.calls.SystemCallReceiver"
        android:exported="false" />
    <service android:name="org.dtelecom.rtc.calls.SystemCallService"
        android:exported="false" android:foregroundServiceType="microphone|mediaPlayback" />
</application>
```

Request notification permission from a visible activity on Android 13 and later. Incoming reports fail if the user has disabled notifications or the incoming channel. Incoming notifications use the high-importance call channel and offer Answer and Decline. Apps eligible for full-screen incoming calls can additionally declare `android.permission.USE_FULL_SCREEN_INTENT`. On Android 12 and later, the SDK uses the system call template for incoming calls when full-screen access is available and for ongoing foreground-service calls. With full-screen access disabled, the incoming notification still offers both actions. Android controls notification presentation according to the user’s settings. [Android call notifications](https://developer.android.com/develop/ui/compose/notifications/call-style) · [Notification permission](https://developer.android.com/develop/ui/compose/notifications/notification-permission)

## Receive or place a call

Pass a stable UUID that identifies the same invitation to every handler. Your native push handler validates the invitation, its recipient and expiry before reporting it. Retain the room locator and credentials in your own authorized storage. Receiving an invitation shows caller controls. Answering starts the foreground service and opens the app’s launcher activity when present.

```kotlin
SystemCalls.reportIncoming(applicationContext, callId, displayName, video = true)

// Report a verified cancellation or hangup from your backend.
SystemCalls.reportRemoteEnd(applicationContext, callId)
```

Place an outgoing call from a visible activity. When room admission succeeds, notify the controller. Your app can also answer, mute and end a call directly. The controller ignores duplicate reports for the active call and remembers the most recent 128 ended UUIDs. Your invitation handler checks expiry and backend state before accepting a delayed delivery.

```kotlin
SystemCalls.startOutgoing(this, callId, displayName, video = false)
// Notify the controller after the room connects.
SystemCalls.connected(this, callId)
SystemCalls.setMuted(this, callId, true)
SystemCalls.end(this, callId)
```

The ongoing foreground service shares audio focus with the room. Android requests microphone access separately. Grant recording permission before publishing a microphone. If it becomes available during an accepted call, call `SystemCalls.resumeOngoing(this, callId)` from the foreground to update the service type. The same method restores the service after relaunch once your backend confirms the call is still active. If the call has expired, use `reportRemoteEnd`. Handle a synchronous start error in the caller and the queued `RESET` action if the service fails during foreground promotion or audio setup. Android's background-start and while-in-use restrictions apply. [Android foreground service types](https://developer.android.com/develop/background-work/services/fgs/service-types) · [Background start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)

## Handle actions across process restarts

Collect queued actions from one application-owned coroutine. The first collection includes events recorded before the UI was available. The SDK stores active call display information and unacknowledged actions in the app’s private preferences. Apps that enable Android backup should exclude the shared preferences file `org.dtelecom.rtc.android.calls.v1.xml` from backup and device transfer. Each action has a stable event ID and a call UUID. Process the head in order. Acknowledge it **after** the room operation or backend update succeeds. A process can exit between the operation and acknowledgement, so use the event ID for idempotent side effects. If a handler fails, restart collection when ready to retry. `pendingActions(context)` gives a synchronous snapshot.

```kotlin
SystemCalls.actions(applicationContext).collect { pending ->
    val event = pending.firstOrNull() ?: return@collect
    val current = SystemCalls.currentCall(applicationContext)
    when (event.type) {
        CallActionType.ANSWER, CallActionType.OUTGOING -> {
            if (current?.id == event.callId) joinFromInvitation(event.callId, event.id)
        }
        CallActionType.MUTE -> {
            if (current?.id == event.callId) roomFor(event.callId)?.setMicrophoneEnabled(event.muted == false)
        }
        CallActionType.DECLINE, CallActionType.END, CallActionType.REMOTE_END, CallActionType.RESET ->
            finishCall(event.callId, event.id)
        else -> updateCallUi(event)
    }
    SystemCalls.acknowledge(applicationContext, event.id)
}
```

Implement `joinFromInvitation`, `roomFor`, `finishCall` and `updateCallUi` in the host app. Resolve the current grant and any app-supplied media encryption key before joining. To exercise the integration locally, call `reportIncoming` from a button in your foreground activity, then answer or decline in the notification. Muting and ending the call use the same event queue as a push-triggered call.
