package org.dtelecom.rtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class RoomAudioOutput { SPEAKER, EARPIECE, WIRED, BLUETOOTH }
data class RoomAudioState(
    val outputs: List<RoomAudioOutput> = emptyList(),
    val selected: RoomAudioOutput? = null,
    val focused: Boolean = false,
    val duplex: Boolean = false
)

/** Output selection affects Android's current communication session. Use null to restore automatic routing. */
class RoomAudioSession internal constructor(context: Context, private val focusChanged: (Boolean) -> Unit) {
    private val controller = AudioController.get(context)
    private val current = MutableStateFlow(RoomAudioState())
    val state = current.asStateFlow()
    private var active = false

    internal fun activate(duplex: Boolean) {
        active = true
        controller.update(this, duplex) { value ->
            current.value = value
            focusChanged(value.focused)
        }
    }

    fun select(output: RoomAudioOutput?) {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Select the audio route on the main thread." }
        check(active) { "Join a room before selecting an audio route." }
        controller.select(this, output)
    }

    /** Resume playback after a permanent focus loss in response to a user action. */
    fun requestFocus(): Boolean {
        check(Looper.myLooper() === Looper.getMainLooper()) { "Request audio focus on the main thread." }
        check(active) { "Join a room before requesting audio focus." }
        return controller.requestFocus()
    }

    internal fun release() {
        if (!active) return
        active = false
        controller.release(this)
        current.value = RoomAudioState()
    }

    companion object {
        internal fun acquireCall(context: Context, onFocusChanged: (Boolean) -> Unit): AutoCloseable {
            val controller = AudioController.get(context)
            val owner = Any()
            var previous: Boolean? = null
            controller.update(owner, true) {
                if (previous != it.focused) { previous = it.focused; onFocusChanged(it.focused) }
            }
            return AutoCloseable { controller.release(owner) }
        }
    }
}

@Suppress("DEPRECATION")
private class AudioController(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private data class Owner(val duplex: Boolean, val notify: (RoomAudioState) -> Unit, var output: RoomAudioOutput? = null)
    private val owners = linkedMapOf<Any, Owner>()
    private var focused = false
    private var communication: Boolean? = null
    private var savedMode = AudioManager.MODE_NORMAL
    private var savedSpeaker = false
    private var savedSco = false
    private var savedDevice: AudioDeviceInfo? = null
    private var request: AudioFocusRequest? = null
    private var requestedRoute: RoomAudioOutput? = null
    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        handler.post { if (owners.isNotEmpty()) { focused = change > 0; notifyOwners() } }
    }
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) { if (owners.isNotEmpty()) applyRoute() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) { if (owners.isNotEmpty()) applyRoute() }
    }
    private var routeListener: AudioManager.OnCommunicationDeviceChangedListener? = null

    fun update(key: Any, duplex: Boolean, notify: (RoomAudioState) -> Unit) {
        val old = owners[key]
        if (old?.duplex == duplex) return
        if (owners.isEmpty()) {
            savedMode = audio.mode
            savedSpeaker = audio.isSpeakerphoneOn
            savedSco = audio.isBluetoothScoOn
            if (Build.VERSION.SDK_INT >= 31) {
                savedDevice = audio.communicationDevice
                val listener = AudioManager.OnCommunicationDeviceChangedListener { if (owners.isNotEmpty()) notifyOwners() }
                routeListener = listener
                audio.addOnCommunicationDeviceChangedListener({ handler.post(it) }, listener)
            }
            audio.registerAudioDeviceCallback(devices, handler)
        }
        owners[key] = Owner(duplex, notify, old?.output)
        configure()
    }

    fun select(key: Any, output: RoomAudioOutput?) {
        val owner = checkNotNull(owners[key])
        require(output == null || available().any { kind(it.type) == output }) { "Audio output is unavailable." }
        owner.output = output
        configure()
    }

    fun release(key: Any) {
        if (owners.remove(key) == null) return
        if (owners.isNotEmpty()) { configure(); return }
        audio.unregisterAudioDeviceCallback(devices)
        if (Build.VERSION.SDK_INT >= 31) {
            routeListener?.let { audio.removeOnCommunicationDeviceChangedListener(it) }
            routeListener = null
            if (requestedRoute != null) {
                audio.clearCommunicationDevice()
                savedDevice?.let { saved ->
                    if (savedMode == AudioManager.MODE_IN_COMMUNICATION && available().any { it.id == saved.id }) audio.setCommunicationDevice(saved)
                }
            }
        } else if (requestedRoute != null) {
            if (audio.isBluetoothScoOn != savedSco) {
                if (savedSco) audio.startBluetoothSco() else audio.stopBluetoothSco()
                audio.isBluetoothScoOn = savedSco
            }
            audio.isSpeakerphoneOn = savedSpeaker
        }
        if (communication == true) audio.mode = savedMode
        abandonFocus()
        savedDevice = null
        requestedRoute = null
        communication = null
        focused = false
    }

    private fun configure() {
        val duplex = owners.values.any { it.duplex || it.output != null }
        if (communication != duplex) {
            if (communication != null) abandonFocus()
            communication = duplex
            if (duplex) audio.mode = AudioManager.MODE_IN_COMMUNICATION else if (audio.mode == AudioManager.MODE_IN_COMMUNICATION) audio.mode = savedMode
            focused = obtainFocus(duplex)
        }
        applyRoute()
    }

    fun requestFocus(): Boolean {
        if (!focused && owners.isNotEmpty()) {
            abandonFocus()
            focused = obtainFocus(communication == true)
            notifyOwners()
        }
        return focused
    }

    private fun obtainFocus(duplex: Boolean): Boolean {
        return if (Build.VERSION.SDK_INT >= 26) {
            val usage = if (duplex) AudioAttributes.USAGE_VOICE_COMMUNICATION else AudioAttributes.USAGE_MEDIA
            val attrs = AudioAttributes.Builder().setUsage(usage).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val next = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true).setOnAudioFocusChangeListener(focusListener, handler).build()
            request = next
            audio.requestAudioFocus(next) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            val stream = if (duplex) AudioManager.STREAM_VOICE_CALL else AudioManager.STREAM_MUSIC
            audio.requestAudioFocus(focusListener, stream, AudioManager.AUDIOFOCUS_GAIN) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26) request?.let { audio.abandonAudioFocusRequest(it) }
        else audio.abandonAudioFocus(focusListener)
        request = null
    }

    private fun available(): List<AudioDeviceInfo> = if (Build.VERSION.SDK_INT >= 31)
        audio.availableCommunicationDevices else audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

    private fun kind(type: Int): RoomAudioOutput? = when(type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> RoomAudioOutput.SPEAKER
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> RoomAudioOutput.EARPIECE
        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> RoomAudioOutput.WIRED
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_HEARING_AID -> RoomAudioOutput.BLUETOOTH
        else -> null
    }

    private fun applyRoute() {
        val outputs = available()
        val chosen = owners.values.lastOrNull { it.output != null }?.output
        val automatic = listOf(RoomAudioOutput.BLUETOOTH, RoomAudioOutput.WIRED, RoomAudioOutput.SPEAKER, RoomAudioOutput.EARPIECE)
        val device = (listOfNotNull(chosen) + automatic).firstNotNullOfOrNull { k -> outputs.firstOrNull { kind(it.type) == k } }
        val target = if (communication == true) device else null
        if (Build.VERSION.SDK_INT >= 31) {
            if (target != null) {
                if (audio.communicationDevice?.id != target.id) audio.setCommunicationDevice(target)
            } else if (requestedRoute != null) audio.clearCommunicationDevice()
        } else {
            if (target != null) {
                val bluetooth = kind(target.type) == RoomAudioOutput.BLUETOOTH
                if (bluetooth != audio.isBluetoothScoOn) {
                    if (bluetooth) audio.startBluetoothSco() else audio.stopBluetoothSco()
                    audio.isBluetoothScoOn = bluetooth
                }
                audio.isSpeakerphoneOn = kind(target.type) == RoomAudioOutput.SPEAKER
            } else if (requestedRoute != null) {
                if (audio.isBluetoothScoOn && !savedSco) { audio.stopBluetoothSco(); audio.isBluetoothScoOn = false }
                audio.isSpeakerphoneOn = savedSpeaker
            }
        }
        requestedRoute = target?.let { kind(it.type) }
        notifyOwners()
    }

    private fun notifyOwners() {
        val outputs = available().mapNotNull { kind(it.type) }.distinct()
        val selected = if (communication == true && Build.VERSION.SDK_INT >= 31) audio.communicationDevice?.let { kind(it.type) }
            else requestedRoute ?: listOf(RoomAudioOutput.BLUETOOTH, RoomAudioOutput.WIRED, RoomAudioOutput.SPEAKER).firstOrNull { it in outputs }
        val state = RoomAudioState(outputs, selected, focused, owners.values.any { it.duplex })
        owners.values.toList().forEach { it.notify(state) }
    }

    companion object {
        private var shared: AudioController? = null
        @Synchronized fun get(context: Context) = shared ?: AudioController(context.applicationContext).also { shared = it }
    }
}
