package org.dtelecom.example.rooms

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.PopupMenu
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.dtelecom.rtc.CameraPreview
import org.dtelecom.rtc.RoomAudioOutput
import com.journeyapps.barcodescanner.ScanOptions
import com.journeyapps.barcodescanner.ScanIntentResult
import org.dtelecom.rtc.RoomVideoView
import okhttp3.OkHttpClient
import org.dtelecom.rtc.Room
import org.dtelecom.rtc.RoomConnectionQuality
import org.dtelecom.rtc.RoomTrackSource
import org.dtelecom.rtc.RoomConnectionState
import org.dtelecom.rtc.RoomParticipant
import org.dtelecom.rtc.RoomState
import org.json.JSONObject

class RoomsActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
    private lateinit var room: Room
    private lateinit var form: LinearLayout
    private lateinit var controls: LinearLayout
    private lateinit var videos: LinearLayout
    private lateinit var status: TextView
    private lateinit var error: TextView
    private lateinit var members: TextView
    private lateinit var chat: TextView
    private lateinit var send: Button
    private lateinit var invite: EditText
    private lateinit var warnings: TextView
    private lateinit var mediaMenu: Button
    private lateinit var join: Button
    private lateinit var microphone: Button
    private lateinit var camera: Button
    private val renderers = mutableMapOf<String, RoomVideoView>()
    private var preview: CameraPreview? = null
    private lateinit var previewButton: Button
    private lateinit var previewView: RoomVideoView
    private val cameraChanges = Mutex()
    private var foreground = false
    private var restoreCamera = false
    private var encryptedMedia = false
    private var role = ""
    private var joining = false
    private var mediaChange = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        room = Room(applicationContext)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val margin = dp(16)
            setPadding(margin, margin, margin, margin)
        }
        val scroll = ScrollView(this).apply { addView(page) }
        scroll.setOnApplyWindowInsetsListener { view, insets ->
            @Suppress("DEPRECATION")
            view.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
            insets
        }
        setContentView(scroll)
        page.text("dTelecom Rooms").textSize = 24f
        status = page.text("")
        error = page.text("")
        form = page.column()
        invite = form.input("Meet or Live invitation")
        invite.isSaveEnabled = false
        form.button("Scan QR code") {
            stopPreview()
            val options = ScanOptions().setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan a Meet or Live invitation").setBeepEnabled(false)
            startActivityForResult(options.createScanIntent(this), SCAN_REQUEST)
        }
        val name = form.input("Your name")
        previewButton = form.button("Preview camera") {
            if (preview != null) stopPreview()
            else if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), PREVIEW_REQUEST)
            } else startPreview()
        }
        previewView = RoomVideoView(this).also {
            it.visibility = View.GONE
            form.addView(it, LinearLayout.LayoutParams(-1, dp(140)))
        }
        val encrypt = CheckBox(this).apply { text = "Encrypt media"; form.addView(this) }
        val key = form.input("Shared media key").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            isSaveEnabled = false
            if (android.os.Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            visibility = View.GONE
        }
        encrypt.setOnCheckedChangeListener { _, enabled ->
            key.visibility = if (enabled) View.VISIBLE else View.GONE
            if (!enabled) key.text.clear()
        }
        join = form.button("Join room") {
            if (joining) return@button
            val mediaKey = if (encrypt.isChecked) key.text.toString() else null
            if (mediaKey != null && mediaKey.isEmpty()) {
                key.error = "Enter the same media key on each participant."
                return@button
            }
            stopPreview()
            joining = true
            render(room.state.value)
            launchAction {
                try {
                    val admission = RoomInvite(invite.text.toString()).join(client, name.text.toString())
                    role = admission.role
                    encryptedMedia = mediaKey != null
                    room.connect(admission.url, admission.token, admission.alternatives, encryptionKey = mediaKey)
                    key.text.clear()
                } finally {
                    joining = false
                    render(room.state.value)
                }
            }
        }
        controls = page.column()
        members = controls.text("")
        warnings = controls.text("")
        microphone = controls.button("Enable microphone") { requestMedia(true) }
        camera = controls.button("Enable camera") { requestMedia(false) }
        mediaMenu = controls.button("Media options") { showMediaOptions() }
        chat = controls.text("")
        val message = controls.input("Message everyone")
        send = controls.button("Send") {
            val text = message.text.toString()
            if (text.isBlank()) return@button
            launchAction {
                val data = JSONObject().put("type", "text").put("message", text)
                    .put("timestamp", System.currentTimeMillis()).toString().toByteArray(Charsets.UTF_8)
                room.send(data, CHAT_TOPIC)
                chat.append("You: $text\n")
                if (message.text.toString() == text) message.text.clear()
            }
        }
        controls.button("Leave room") { launchAction { room.disconnect() } }
        videos = controls.column()
        scope.launch { room.state.collect { render(it) } }
        scope.launch {
            room.dataMessages.collect { event ->
                if (event.topic == CHAT_TOPIC && event.reliable) {
                    val body = runCatching { JSONObject(event.data.toString(Charsets.UTF_8)) }.getOrNull()
                    val text = body?.opt("message") as? String
                    if (text != null && body.optString("type", "text") == "text") {
                        chat.append("${event.sender?.let(::displayName) ?: "Participant"}: $text\n")
                    }
                }
            }
        }
    }

    @Deprecated("Activity result callback")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            SCAN_REQUEST -> {
                val text = ScanIntentResult.parseActivityResult(resultCode, data)?.contents ?: return
                try {
                    RoomInvite(text)
                    invite.setText(text)
                    error.text = ""
                } catch (_: Exception) {
                    error.text = "Scan a valid Meet or Live invitation."
                }
            }
            SCREEN_REQUEST -> if (resultCode == RESULT_OK && data != null) {
                launchAction { room.startScreenShare(resultCode, data) }
            }
        }
    }

    private fun showMediaOptions() {
        val state = room.state.value
        val menu = PopupMenu(this, mediaMenu)
        if (state.cameraEnabled) menu.menu.add("Switch camera").setOnMenuItemClickListener {
            launchAction { room.switchCamera() }; true
        }
        if (state.localParticipant?.canPublish == true && role != "viewer") {
            menu.menu.add(if (state.screenShareEnabled) "Stop screen share" else "Share screen").setOnMenuItemClickListener {
                if (state.screenShareEnabled) launchAction { room.stopScreenShare() }
                else startActivityForResult(room.screenCaptureIntent(), SCREEN_REQUEST)
                true
            }
        }
        menu.menu.add("Audio output").setOnMenuItemClickListener {
            val outputs = room.audio.state.value.outputs
            val labels = listOf("Automatic") + outputs.map {
                when (it) {
                    RoomAudioOutput.SPEAKER -> "Speaker"
                    RoomAudioOutput.EARPIECE -> "Earpiece"
                    RoomAudioOutput.WIRED -> "Wired headset"
                    RoomAudioOutput.BLUETOOTH -> "Bluetooth"
                }
            }
            AlertDialog.Builder(this).setTitle("Audio output").setItems(labels.toTypedArray()) { _, index ->
                launchAction { room.audio.select(outputs.getOrNull(index - 1)) }
            }.show()
            true
        }
        menu.show()
    }

    private fun startPreview() = launchAction {
        cameraChanges.withLock {
            if (!foreground || joining || room.state.value.connectionState != RoomConnectionState.DISCONNECTED || preview != null) return@withLock
            val camera = CameraPreview.start(applicationContext)
            if (!foreground || joining || room.state.value.connectionState != RoomConnectionState.DISCONNECTED) {
                camera.close()
            } else {
                preview = camera
                previewView.visibility = View.VISIBLE
                camera.bind(previewView)
                previewButton.text = "Stop preview"
            }
        }
    }

    private fun stopPreview() {
        preview?.close()
        preview = null
        previewView.clear()
        previewView.visibility = View.GONE
        previewButton.text = "Preview camera"
    }

    private fun requestMedia(mic: Boolean) {
        if (mediaChange || role == "viewer") return
        val permission = if (mic) Manifest.permission.RECORD_AUDIO else Manifest.permission.CAMERA
        if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(permission), if (mic) MIC_REQUEST else CAMERA_REQUEST)
        } else toggleMedia(mic)
    }

    @Deprecated("Activity permission callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PREVIEW_REQUEST) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startPreview()
            else error.text = "Camera access is required for preview."
            return
        }
        if (requestCode != MIC_REQUEST && requestCode != CAMERA_REQUEST) return
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            if (room.state.value.connectionState == RoomConnectionState.CONNECTED) toggleMedia(requestCode == MIC_REQUEST)
        } else error.text = "Permission is required to publish this track."
    }

    private fun toggleMedia(mic: Boolean) {
        if (mediaChange || role == "viewer") return
        mediaChange = true
        render(room.state.value)
        launchAction {
            try {
                val current = room.state.value
                if (mic) room.setMicrophoneEnabled(!current.microphoneEnabled)
                else room.setCameraEnabled(!current.cameraEnabled)
            } finally { mediaChange = false; render(room.state.value) }
        }
    }

    private fun render(state: RoomState) {
        val connected = state.connectionState == RoomConnectionState.CONNECTED
        val recovering = state.connectionState == RoomConnectionState.RECONNECTING
        val inRoom = connected || recovering
        status.text = when {
            recovering -> "Reconnecting…"
            connected -> "Joined as $role"
            joining -> "Joining…"
            else -> "Open an invitation"
        }
        form.visibility = if (inRoom) View.GONE else View.VISIBLE
        controls.visibility = if (inRoom) View.VISIBLE else View.GONE
        join.isEnabled = !joining
        send.isEnabled = connected && state.localParticipant?.canPublishData == true
        val canPublish = role != "viewer" && state.localParticipant?.canPublish == true
        microphone.visibility = if (canPublish) View.VISIBLE else View.GONE
        camera.visibility = microphone.visibility
        mediaMenu.isEnabled = connected
        microphone.isEnabled = connected && !mediaChange
        camera.isEnabled = microphone.isEnabled
        microphone.text = if (state.microphoneEnabled) "Mute microphone" else "Enable microphone"
        camera.text = if (state.cameraEnabled) "Disable camera" else "Enable camera"
        val people = listOfNotNull(state.localParticipant) + state.participants
        members.text = people.joinToString("\n") { person ->
            buildList {
                add(displayName(person))
                if (person.isSpeaking) add("Speaking")
                if (person.connectionQuality == RoomConnectionQuality.POOR) add("Poor connection")
                if (person.publications.none { it.source == RoomTrackSource.CAMERA && !it.muted }) add("Camera off")
            }.joinToString(" · ")
        }
        if (!inRoom && !joining) {
            chat.text = ""
            restoreCamera = false
        }
        state.lastError?.let { error.text = it }
        warnings.text = (listOfNotNull("Encrypted media".takeIf { encryptedMedia && inRoom }) +
            state.encryptionWarnings.values.distinct()).joinToString("\n")
        warnings.visibility = if (warnings.text.isEmpty()) View.GONE else View.VISIBLE
        val present = mutableSetOf<String>()
        for (person in people) {
            val local = person.id == state.localParticipant?.id
            for (publication in person.publications) {
                if (publication.videoTrack == null || publication.muted) continue
                present += publication.id
                val view = renderers.getOrPut(publication.id) {
                    RoomVideoView(this).also { videos.addView(it, LinearLayout.LayoutParams(-1, dp(180))) }
                }
                val localCamera = local && publication.source == RoomTrackSource.CAMERA
                view.contentDescription = "${displayName(person)} · ${publication.name}"
                view.bind(room, publication, local = local, mirror = localCamera && state.cameraFrontFacing)
            }
        }
        for (id in renderers.keys.toList()) if (id !in present) releaseRenderer(id)
    }

    private fun releaseRenderer(id: String) {
        val view = renderers.remove(id) ?: return
        view.clear()
        videos.removeView(view)
    }

    private fun launchAction(block: suspend () -> Unit) {
        error.text = ""
        scope.launch {
            try { block() } catch (cancel: CancellationException) { throw cancel }
            catch (failure: Exception) { error.text = failure.localizedMessage ?: "Room operation failed." }
        }
    }

    override fun onStart() {
        super.onStart()
        foreground = true
        scope.launch {
            cameraChanges.withLock {
                if (restoreCamera && foreground && room.state.value.connectionState == RoomConnectionState.CONNECTED) {
                    restoreCamera = false
                    try { room.setCameraEnabled(true) } catch (failure: Exception) { error.text = failure.localizedMessage }
                }
            }
        }
    }

    override fun onStop() {
        foreground = false
        stopPreview()
        scope.launch {
            cameraChanges.withLock {
                if (!foreground && room.state.value.connectionState == RoomConnectionState.CONNECTED && room.state.value.cameraEnabled) {
                    try {
                        room.setCameraEnabled(false)
                        restoreCamera = true
                    } catch (failure: Exception) { error.text = failure.localizedMessage }
                }
            }
        }
        super.onStop()
    }

    override fun onDestroy() {
        for (id in renderers.keys.toList()) releaseRenderer(id)
        scope.cancel()
        CoroutineScope(Dispatchers.Main.immediate).launch { room.disconnect() }
        super.onDestroy()
    }

    private fun displayName(participant: RoomParticipant) = participant.name.ifBlank { participant.identity }
    private fun dp(value: Int) = (value * resources.displayMetrics.density + 0.5f).toInt()
    private fun LinearLayout.column() = LinearLayout(context).also { it.orientation = LinearLayout.VERTICAL; addView(it) }
    private fun LinearLayout.text(value: String) = TextView(context).also { it.text = value; addView(it) }
    private fun LinearLayout.input(label: String) = EditText(context).also { it.hint = label; it.setSingleLine(); addView(it) }
    private fun LinearLayout.button(label: String, action: () -> Unit) = Button(context).also {
        it.text = label
        it.setOnClickListener { action() }
        addView(it)
    }

    companion object {
        private const val PREVIEW_REQUEST = 5
        private const val SCAN_REQUEST = 3
        private const val SCREEN_REQUEST = 4
        private const val MIC_REQUEST = 1
        private const val CAMERA_REQUEST = 2
        private const val CHAT_TOPIC = "lk-chat-topic"
    }
}
