# dTelecom RTC for Android

Use the Kotlin room client to join a dTelecom room from a native Android app. The project includes the RTC library and a Rooms example for dTelecom Meet and Live invitation links.

[![Kotlin SDK and Rooms](https://github.com/dTelecom/client-sdk-android/actions/workflows/test.yml/badge.svg?branch=main)](https://github.com/dTelecom/client-sdk-android/actions/workflows/test.yml)

## Add the SDK

The Android SDK is available from Maven Central. [Version 1.0.1](https://central.sonatype.com/artifact/org.dtelecom/rtc-android/1.0.1)

In an Android app with a minimum SDK of 24, configure `google()` and `mavenCentral()` in Gradle. Add the dependency to the app module:

```kotlin
dependencies {
    implementation("org.dtelecom:rtc-android:1.0.1")
}
```

## Build from source

Open this checkout as a Gradle project with Android SDK Platform 36 and Build Tools 36 installed. The library and sample support Android API 24 and later. Build the debug app and run the library unit tests with the wrapper:

```sh
./gradlew :examples:rooms:assembleDebug :rtc:testDebugUnitTest
```

Run the `examples:rooms` application, scan the QR code from **Invite** in Meet or Live or paste its invitation, enter a name, and join. A signed host link grants the host role when accepted by its issuer. A viewer can watch and send room chat. For camera or microphone publication the app requests the corresponding Android permission when the user enables it.

## Join from Kotlin

Retain the room for the lifetime of the call. Your backend supplies an individual participant token, a primary WebSocket URL and any ranked alternatives. Keep project credentials on your backend.

```kotlin
import android.content.Context
import org.dtelecom.rtc.Room

suspend fun join(context: Context, url: String, token: String, fallbacks: List<String>): Room {
    val room = Room(context.applicationContext)
    room.connect(url, token, fallbacks)
    return room
}
```

Observe `room.state` for participants and their publications. Collect `room.dataMessages` for sender, topic and payload. Call `room.disconnect()` when the call ends. The Rooms example uses the same reliable room-wide chat format as the web examples.

During a connection interruption, keep the same `Room` and observe `RoomConnectionState.RECONNECTING`. The SDK uses the latest token supplied by the server, tries to resume the session on its current node when possible, and can rejoin through the ranked URLs. A full rejoin creates new native track handles. Update renderers from the latest participant state and wait for `CONNECTED` before publishing or sending another message. An app can call `disconnect()` while recovery is in progress.

Use `setSubscribed(false, publicationId)` to opt out of a remote track and `setTrackSettings(publicationId, visible, width, height)` to request video dimensions. When a full rejoin changes track IDs, the SDK reapplies preferences to a track that can be identified uniquely by its publisher identity, source and name.

## Media and screen sharing

Collect `room.state` to obtain the local and remote publications. A `RoomVideoView` binds to a publication and reports its visible size. Update the binding when room state changes, and call `clear()` when removing the view. In Compose, host it in `AndroidView`:

```kotlin
AndroidView(
    factory = { context -> RoomVideoView(context) },
    onReset = { view -> view.clear() },
    update = { view -> view.bind(room, publication) },
    onRelease = { view -> view.clear() },
)
```

Request the Android microphone or camera permission when the user chooses to publish. Use `setMicrophoneEnabled`, `setCameraEnabled`, and `switchCamera` on the room. For screen sharing, launch `room.screenCaptureIntent()` and pass the successful consent result to `room.startScreenShare(resultCode, data)`. Call `room.stopScreenShare()` to end the share. Request fresh system consent for the next share. Observe `room.audio.state` for available outputs and call `room.audio.select(output)` to change routes.

## Encrypted media

To encrypt media in a meeting or livestream, supply the same nonempty key on each participant before joining. Preserve all characters, including spaces. Your app distributes the key. Pass it separately from the invitation URL:

```kotlin
room.connect(url, token, fallbackUrls, encryptionKey = sharedKey)
```

Browser participants in an encrypted room use the dTelecom JS room client with its encryption worker and the same key. For a call with the standard Meet or Live web interface, leave **Encrypt media** off in Rooms. The room retains its supplied key through reconnection. Observe `room.state` for publication-specific encryption warnings. Media encryption covers audio and video. Reliable room chat continues to use the room data channel.

[Media integration](docs/media.md) · [Native calling](docs/calling.md) · [Rooms example](examples/rooms/) · [License](LICENSE) · [Attribution](NOTICE)

[Dependency checks and publishing](docs/publishing.md)
