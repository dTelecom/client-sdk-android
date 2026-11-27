# Android media

The host app declares `android.permission.CAMERA` and `android.permission.RECORD_AUDIO` for the sources it publishes. Request each permission when the user selects that source. Viewers can join, receive audio and video, and send permitted room data without requesting capture permissions. The token determines which sources a participant can publish.

## Video

Bind a publication from the latest room snapshot to a `RoomVideoView`. Use the same view for a stable publication ID and call `clear()` when removing the tile. The view handles clipped or hidden tiles, window visibility, and multiple views displaying the same track. The room sends the largest visible dimensions to the server. The default scaling fits the video within the tile. Pass `fill = true` to crop it instead.

```kotlin
val tile = RoomVideoView(context)
tile.bind(room, publication)
```

Compose apps can host the same native view.

```kotlin
AndroidView(
    factory = { RoomVideoView(it) },
    update = { it.bind(room, publication) },
    onRelease = { it.clear() }
)
```

For a local camera tile, pass `local = true` and use `mirror = room.state.value.cameraFrontFacing`. To preview before joining, call `CameraPreview.start(context)` after obtaining camera permission and bind the preview to a `RoomVideoView`. Rebind after `switchCamera()` if the mirror setting changes. Close the preview when the Activity stops or before enabling the camera in the room. Camera and microphone toggles retain their publication IDs. To release the capture and remove the publication, use `room.unpublish(RoomTrackSource.CAMERA)` or `MICROPHONE`.

Set `room.videoOptions = VideoPublishOptions(codec = RoomVideoCodec.VP8, simulcast = true)` before enabling video to request layered video. The default requests a single VP8 layer. Query `room.supportedVideoCodecs()` for device capabilities. H.264 requires compatible encoding support on the device. Ordinary microphone publications permit Opus RED by default. Set `room.audioRedEnabled = false` before enabling the microphone to turn it off. Media encryption disables RED for each encrypted publication.

## Audio and processing

The room obtains audio focus when joining. An audio-only viewer can remain in playback mode. Enabling the microphone selects communication mode. Observe `room.audio.state` to display available outputs, current route, duplex state and focus. Call `room.audio.select(output)` on the main thread for a listed output, or `room.audio.select(null)` to use automatic routing. Android determines available devices. Android 15 and later require a foreground app or an appropriate running foreground service to obtain focus. Transient focus gain resumes room playout. After a permanent focus loss, call `room.audio.requestFocus()` on the main thread in response to a user action. The SDK releases focus and its route selection when the session ends.

To process the captured microphone before encoding and encryption, install a buffer callback. The buffer and timestamp belong to the capture thread. Process complete frames within the supplied byte count and return the timestamp before the callback ends. Check the format, channel count and sample rate on each callback. The included signed 16-bit gain processor supports mono and multichannel capture.

```kotlin
MicrophoneProcessing.setProcessor(MicrophoneGain(0.5f))
// Restore ordinary microphone capture.
MicrophoneProcessing.setProcessor(null)
```

## Screen sharing

Launch the system consent UI from a visible Activity. The SDK manifest includes its media-projection foreground service and permissions. The service displays a notification with a stop action. The SDK receives the screen consent result locally and uses it for this sharing session. Obtain new consent after stopping before publishing another screen share.

```kotlin
val shareScreen = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
    if (result.resultCode == Activity.RESULT_OK && result.data != null) {
        lifecycleScope.launch { room.startScreenShare(result.resultCode, result.data) }
    }
}

// From the user's Share screen action
shareScreen.launch(room.screenCaptureIntent())
```

Use `room.stopScreenShare()` to stop the capture. Observe `room.state.value.screenShareEnabled` to update the UI when sharing ends from Android system controls. Video screen sharing can run alongside the local camera. Remote screen publications have source `RoomTrackSource.SCREEN_SHARE`.
