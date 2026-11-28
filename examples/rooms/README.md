# Rooms for Android

Open the repository in Android Studio and run the `examples:rooms` app. Open **Invite** in [dTelecom Meet](https://dtelecom-meet.vercel.app/) or [dTelecom Live](https://dtelecom-live.vercel.app/). A Live host can select **Show host QR** for a host invitation. Scan the invitation QR in Rooms or paste the copied link, enter a display name, and join.

<img src="images/rooms-entry.png" alt="Android Rooms join form with invitation, QR scanner, display name and encryption controls" width="300">

- A Meet guest can publish audio and video. A Live viewer can watch and use room chat. Use the signed host invitation from Live to broadcast from Android.
- Camera preview is optional. Microphone and camera publishing use separate controls. **Media options** contains the audio route selector, camera switch and system screen-sharing prompt. Stop a share from the app or its foreground notification.
- For an encrypted session, select **Encrypt media** and enter the exact same key on each participating client. Share the key separately from the invite. Browser peers must enable the dTelecom JS encryption worker; use an ordinary unencrypted session to join the standard Meet and Live web interfaces.
- If connectivity drops, the app keeps the room open while the SDK reconnects. **Leave room** ends the session even while offline.

The example uses the hosted invitation issuer. An application with its own backend supplies its own participant grant to the SDK. [SDK guide](../../README.md)

## Run the example tests

Start an Android emulator, then run `./gradlew :examples:rooms:connectedDebugAndroidTest` from the repository root. The tests open the join form and exercise Meet and Live invitation handling with a local admission response.
