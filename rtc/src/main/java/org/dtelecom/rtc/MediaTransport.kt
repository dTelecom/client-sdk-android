package org.dtelecom.rtc

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.suspendCancellableCoroutine
import livekit.org.webrtc.*
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal data class MediaIceServer(val urls: List<String>, val username: String = "", val credential: String = "") {
    fun native(): PeerConnection.IceServer = PeerConnection.IceServer.builder(urls)
        .setUsername(username)
        .setPassword(credential)
        .setTlsCertPolicy(PeerConnection.TlsCertPolicy.TLS_CERT_POLICY_SECURE)
        .createIceServer()
}

private val udpTransport = Regex("[?&]transport=udp(?:&|$)", RegexOption.IGNORE_CASE)

internal fun List<MediaIceServer>.turnTlsServers(alreadyRelayOnly: Boolean = false): List<MediaIceServer> {
    if (alreadyRelayOnly && none { server ->
        server.urls.any { it.startsWith("turn:", true) || (it.startsWith("turns:", true) && udpTransport.containsMatchIn(it)) }
    }) return emptyList()
    return mapNotNull { server ->
        val urls = server.urls.filter { it.startsWith("turns:", true) && !udpTransport.containsMatchIn(it) }
        if (urls.isEmpty()) null else server.copy(urls = urls)
    }
}

internal data class MediaDataChannelInfo(val label: String, val id: Int, val publisher: Boolean)

/** Room serializes its operations on the main dispatcher. WebRTC calls its listeners on native threads. */
internal class MediaTransport(
    context: Context,
    private val iceServers: List<MediaIceServer>,
    private val relayOnly: Boolean = false,
    private val cameraProvider: ((Context) -> VideoCapturer)? = null,
    encryptionKey: String? = null
) {
    private val context = context.applicationContext
    private var turnTlsOnly = false
    private val main = Handler(Looper.getMainLooper())
    private val engine = MediaEngine.get(this.context)
    val eglContext: EglBase.Context get() = engine.egl.eglBaseContext

    private val encryption: MediaEncryption?
    private data class IncomingTrack(val stream: String, val track: MediaStreamTrack, var active: Boolean = false)
    private val encryptedIncoming = mutableMapOf<String, IncomingTrack>()
    var admitEncrypted: ((String, MediaStreamTrack) -> Boolean)? = null
    var onEncryptionState: ((String, FrameCryptor.FrameCryptionState) -> Unit)?
        get() = encryption?.onState
        set(value) { encryption?.onState = value }

    private val publisher: PeerConnection
    private val subscriber: PeerConnection
    private val channels = mutableMapOf<Boolean, DataChannel>()
    private val incoming = mutableListOf<DataChannel>()
    private val pendingCandidates = mutableMapOf<Boolean, MutableList<IceCandidate>>()
    private val awaitingRestartDescription = mutableSetOf<Boolean>()
    private val senders = mutableMapOf<String, RtpSender>()
    private val senderLayers = mutableMapOf<String, List<PublishLayer>>()
    private var audioSource: AudioSource? = null
    private var microphone: AudioTrack? = null
    private var camera: MediaCapture? = null
    @Volatile private var closed = false

    var onCandidate: ((Boolean, String) -> Unit)? = null
    var onState: ((Boolean, PeerConnection.PeerConnectionState) -> Unit)? = null
    var onTrack: ((String, MediaStreamTrack) -> Unit)? = null
    var onTrackRemoved: ((String) -> Unit)? = null
    var onData: ((ByteArray) -> Unit)? = null

    init {
        val cfg = configuration(iceServers)
        publisher = checkNotNull(engine.factory.createPeerConnection(cfg, observer(true))) { "Could not create the publisher." }
        try {
            subscriber = checkNotNull(engine.factory.createPeerConnection(cfg, observer(false))) { "Could not create the subscriber." }
            try {
                for (reliable in listOf(true, false)) {
                    val label = if (reliable) "_reliable" else "_lossy"
                    val options = DataChannel.Init().also {
                        it.ordered = true
                        if (!reliable) it.maxRetransmits = 0
                    }
                    val channel = checkNotNull(publisher.createDataChannel(label, options)) { "Could not create the room data channel." }
                    channels[reliable] = channel
                    listen(channel)
                }
                encryption = encryptionKey?.let { MediaEncryption(engine.factory, it) }
            } catch (e: Throwable) {
                channels.values.forEach(::closeChannel)
                subscriber.dispose()
                throw e
            }
        } catch (e: Throwable) {
            closed = true
            publisher.dispose()
            throw e
        }
    }

    private fun configuration(servers: List<MediaIceServer>) =
        PeerConnection.RTCConfiguration(servers.map { it.native() }).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            enableImplicitRollback = true
            cryptoOptions = CryptoOptions.builder().setEnableGcmCryptoSuites(true)
                .setEnableAes128Sha1_32CryptoCipher(false).setEnableEncryptedRtpHeaderExtensions(false)
                .setRequireFrameEncryption(false).createCryptoOptions()
            if (relayOnly || turnTlsOnly) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }

    fun initialTurnTlsServers() = iceServers.turnTlsServers(alreadyRelayOnly = relayOnly)

    fun updateIceServers(servers: List<MediaIceServer>, requireTurnTls: Boolean = turnTlsOnly) {
        ensureOpen()
        val effective = if (requireTurnTls) servers.turnTlsServers() else servers
        if (effective.isEmpty()) throw unavailable()
        turnTlsOnly = requireTurnTls
        val config = configuration(effective)
        if (!publisher.setConfiguration(config) || !subscriber.setConfiguration(config)) throw unavailable()
    }

    /** The deployed server uses the subscriber's negotiated offer and answer to restore subscriptions. */
    fun subscriberDescriptions(): Pair<String, String>? {
        ensureOpen()
        val offer = subscriber.remoteDescription ?: return null
        val answer = subscriber.localDescription ?: return null
        return offer.description to answer.description
    }

    fun prepareForIceRestart() {
        ensureOpen()
        // The old remote descriptions remain installed while the resumed signal brings new ICE credentials.
        pendingCandidates.clear()
        awaitingRestartDescription.addAll(listOf(true, false))
    }

    fun isConnected(publisher: Boolean): Boolean {
        if (closed || publisher in awaitingRestartDescription) return false
        val peer = if (publisher) this.publisher else subscriber
        return peer.connectionState() == PeerConnection.PeerConnectionState.CONNECTED
    }

    suspend fun publisherOffer(iceRestart: Boolean = false): String {
        ensureOpen()
        if (iceRestart) {
            awaitingRestartDescription.add(true)
            publisher.restartIce()
        }
        val offer = createDescription(publisher, true)
        setDescription(publisher, true, offer)
        return offer.description
    }

    suspend fun applyPublisher(answer: String) {
        setDescription(publisher, false, SessionDescription(SessionDescription.Type.ANSWER, answer))
        drainCandidates(true)
    }

    suspend fun answerSubscriber(offer: String): String {
        encryption?.prepare(offer, subscriber) { inactive ->
            setDescription(subscriber, false, SessionDescription(SessionDescription.Type.OFFER, inactive))
        }
        setDescription(subscriber, false, SessionDescription(SessionDescription.Type.OFFER, offer))
        refreshEncryptedReceivers()
        drainCandidates(false)
        val answer = createDescription(subscriber, false)
        setDescription(subscriber, true, answer)
        return answer.description
    }

    private open class DescriptionObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription) {}
        override fun onCreateFailure(error: String) {}
        override fun onSetSuccess() {}
        override fun onSetFailure(error: String) {}
    }

    private suspend fun createDescription(peer: PeerConnection, offer: Boolean): SessionDescription {
        ensureOpen()
        return suspendCancellableCoroutine { continuation ->
            val result = object : DescriptionObserver() {
                override fun onCreateSuccess(sdp: SessionDescription) { continuation.resume(sdp) }
                override fun onCreateFailure(error: String) { continuation.resumeWithException(IllegalStateException(error)) }
            }
            if (offer) peer.createOffer(result, MediaConstraints()) else peer.createAnswer(result, MediaConstraints())
        }
    }

    private suspend fun setDescription(peer: PeerConnection, local: Boolean, sdp: SessionDescription) {
        ensureOpen()
        suspendCancellableCoroutine<Unit> { continuation ->
            val result = object : DescriptionObserver() {
                override fun onSetSuccess() { continuation.resume(Unit) }
                override fun onSetFailure(error: String) { continuation.resumeWithException(IllegalStateException(error)) }
            }
            if (local) peer.setLocalDescription(result, sdp) else peer.setRemoteDescription(result, sdp)
        }
    }

    suspend fun addCandidate(json: String, publisher: Boolean) {
        ensureOpen()
        val obj = JSONObject(json)
        val sdp = obj.optString("candidate")
        if (sdp.isEmpty()) return
        val mid = if (obj.isNull("sdpMid")) null else obj.getString("sdpMid")
        val candidate = IceCandidate(mid, obj.optInt("sdpMLineIndex", 0), sdp)
        val peer = if (publisher) this.publisher else subscriber
        if (peer.remoteDescription == null || publisher in awaitingRestartDescription)
            pendingCandidates.getOrPut(publisher) { mutableListOf() }.add(candidate)
        else applyCandidate(peer, candidate)
    }

    private suspend fun drainCandidates(isPublisher: Boolean) {
        val peer = if (isPublisher) publisher else subscriber
        awaitingRestartDescription.remove(isPublisher)
        pendingCandidates.remove(isPublisher)?.forEach { applyCandidate(peer, it) }
    }

    private suspend fun applyCandidate(peer: PeerConnection, candidate: IceCandidate) {
        ensureOpen()
        suspendCancellableCoroutine<Unit> { continuation ->
            peer.addIceCandidate(candidate, object : AddIceObserver {
                override fun onAddSuccess() { continuation.resume(Unit) }
                override fun onAddFailure(error: String) { continuation.resumeWithException(IllegalStateException(error)) }
            })
        }
    }

    fun prepareMicrophone(): AudioTrack {
        ensureOpen()
        microphone?.let { return it }
        requirePermission(Manifest.permission.RECORD_AUDIO)
        val source = engine.factory.createAudioSource(MediaConstraints())
        try {
            return engine.factory.createAudioTrack(UUID.randomUUID().toString(), source).also {
                audioSource = source
                microphone = it
            }
        } catch (e: Throwable) {
            source.dispose()
            throw e
        }
    }

    fun prepareCamera(frontFacing: Boolean = true, startEnabled: Boolean = true): VideoTrack {
        ensureOpen()
        camera?.let { return it.track }
        if (cameraProvider == null) requirePermission(Manifest.permission.CAMERA)
        return MediaCapture.create(context, engine, cameraProvider, preferFront = frontFacing, startEnabled = startEnabled).also { camera = it }.track
    }

    val frontFacing: Boolean? get() = camera?.frontFacing
    fun setPlayout(enabled: Boolean) { if (!closed) subscriber.setAudioPlayout(enabled) }

    private fun requirePermission(permission: String) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Grant $permission before enabling this source.")
        }
    }

    fun setCaptureEnabled(track: MediaStreamTrack, enabled: Boolean) {
        ensureOpen()
        if (track === camera?.track) camera?.enable(enabled)
        check(track.setEnabled(enabled)) { "Could not change the track's enabled state." }
    }

    suspend fun switchCamera() {
        ensureOpen()
        val capture = checkNotNull(camera) { "Publish a camera before switching lenses." }
        capture.switchCamera()
    }

    fun publish(track: MediaStreamTrack, layers: List<PublishLayer> = emptyList(), codec: RoomVideoCodec = RoomVideoCodec.VP8, audioRed: Boolean = true) {
        ensureOpen()
        val id = track.id()
        check(!senders.containsKey(id)) { "This track is already published." }
        val options = RtpTransceiver.RtpTransceiverInit(
            if (encryption == null) RtpTransceiver.RtpTransceiverDirection.SEND_ONLY else RtpTransceiver.RtpTransceiverDirection.INACTIVE,
            listOf(UUID.randomUUID().toString()), layers.map { it.encoding() }
        )
        val transceiver = publisher.addTransceiver(track, options)
        try {
            if (track is VideoTrack) {
                val codecs = engine.factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
                val preferred = codecs.sortedBy { if (it.name.equals(codec.name, ignoreCase = true)) 0 else 1 }
                transceiver.setCodecPreferences(preferred).throwError()
            }
            if ((encryption != null || !audioRed) && track is AudioTrack) {
                val codecs = engine.factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO).codecs
                transceiver.setCodecPreferences(codecs.filterNot { it.name.equals("red", true) }).throwError()
            }
            encryption?.protectSender(transceiver, track)
            senders[id] = transceiver.sender
            if (layers.isNotEmpty()) senderLayers[id] = layers
        } catch (e: Throwable) {
            encryption?.releaseSender(id)
            publisher.removeTrack(transceiver.sender)
            throw e
        }
    }

    fun setPublishingQualities(track: MediaStreamTrack, qualities: Map<livekit.LivekitModels.VideoQuality, Boolean>) {
        val sender = senders[track.id()] ?: return
        val layers = senderLayers[track.id()] ?: return
        val parameters = sender.parameters
        var changed = false
        for (encoding in parameters.encodings) {
            val layer = layers.firstOrNull { it.rid.orEmpty() == encoding.rid.orEmpty() } ?: continue
            val active = qualities[layer.quality] ?: continue
            if (encoding.active != active) { encoding.active = active; changed = true }
        }
        if (changed) sender.setParameters(parameters)
    }

    fun unpublish(track: MediaStreamTrack) {
        if (closed || track.isDisposed) return
        senderLayers.remove(track.id())
        encryption?.releaseSender(track.id())
        senders.remove(track.id())?.let { publisher.removeTrack(it) }
        if (track === camera?.track) {
            camera?.close()
            camera = null
        }
        if (track === microphone) {
            microphone?.dispose()
            audioSource?.dispose()
            microphone = null
            audioSource = null
        }
    }

    fun isDataOpen(reliable: Boolean): Boolean = !closed && channels[reliable]?.state() == DataChannel.State.OPEN

    fun send(data: ByteArray, reliable: Boolean) {
        check(isDataOpen(reliable) && channels.getValue(reliable).send(DataChannel.Buffer(ByteBuffer.wrap(data), true))) {
            "The room data channel is unavailable."
        }
    }

    fun dataChannels(): List<MediaDataChannelInfo> =
        if (closed) emptyList() else
            (channels.values.map { MediaDataChannelInfo(it.label(), it.id(), true) } +
                incoming.map { MediaDataChannelInfo(it.label(), it.id(), false) }).filter { it.id >= 0 }

    suspend fun statistics(publisher: Boolean): RTCStatsReport {
        ensureOpen()
        val peer = if (publisher) this.publisher else subscriber
        return suspendCancellableCoroutine { continuation -> peer.getStats { report -> continuation.resume(report) } }
    }

    private fun post(action: () -> Unit) { main.post { if (!closed) action() } }

    private fun observer(isPublisher: Boolean) = object : PeerConnection.Observer {
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) = post { onState?.invoke(isPublisher, state) }
        override fun onIceCandidate(candidate: IceCandidate) {
            val json = JSONObject().put("candidate", candidate.sdp)
                .put("sdpMLineIndex", candidate.sdpMLineIndex).put("sdpMid", candidate.sdpMid ?: JSONObject.NULL).toString()
            post { onCandidate?.invoke(isPublisher, json) }
        }
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            if (closed || isPublisher) return
            val stream = streams.firstOrNull()?.id ?: return
            val track = receiver.track() ?: return
            if (encryption == null) { post { onTrack?.invoke(stream, track) }; return }
            track.setEnabled(false)
            val id = receiver.id()
            post {
                encryption.observe(id, stream)
                encryptedIncoming.put(id, IncomingTrack(stream, track))?.let { old ->
                    if (old.active && !old.track.isDisposed) onTrackRemoved?.invoke(old.track.id())
                }
                refreshEncryptedReceivers()
            }
        }
        override fun onRemoveTrack(receiver: RtpReceiver) {
            if (closed || isPublisher) return
            val id = receiver.track()?.id() ?: return
            val receiverId = receiver.id()
            post {
                val old = encryptedIncoming[receiverId]
                if (old == null || (!old.track.isDisposed && old.track.id() == id)) {
                    encryptedIncoming.remove(receiverId)
                    onTrackRemoved?.invoke(id)
                }
            }
        }
        override fun onDataChannel(channel: DataChannel) {
            main.post {
                if (closed || channel.label() !in setOf("_reliable", "_lossy")) {
                    channel.close()
                    channel.dispose()
                } else {
                    incoming += channel
                    listen(channel)
                }
            }
        }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
        override fun onSignalingChange(state: PeerConnection.SignalingState) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onRenegotiationNeeded() {}
    }

    fun refreshEncryptedReceivers() {
        val crypto = encryption ?: return
        for ((id, incoming) in encryptedIncoming) {
            if (incoming.track.isDisposed) continue
            val allowed = crypto.prepared(id, incoming.stream, incoming.track) &&
                admitEncrypted?.invoke(incoming.stream, incoming.track) == true
            if (incoming.track.enabled() != allowed) incoming.track.setEnabled(allowed)
            if (incoming.active == allowed) continue
            incoming.active = allowed
            if (allowed) onTrack?.invoke(incoming.stream, incoming.track)
            else onTrackRemoved?.invoke(incoming.track.id())
        }
    }

    private fun listen(channel: DataChannel) {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {}
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (!buffer.binary || closed) return
                // The native buffer is borrowed until this callback returns.
                val bytes = ByteArray(buffer.data.remaining())
                buffer.data.get(bytes)
                post { onData?.invoke(bytes) }
            }
        })
    }

    private fun closeChannel(channel: DataChannel) {
        channel.unregisterObserver()
        channel.close()
        channel.dispose()
    }

    fun close() {
        if (closed) return
        closed = true
        encryptedIncoming.values.forEach { if (!it.track.isDisposed) it.track.setEnabled(false) }
        encryptedIncoming.clear()
        encryption?.close()
        admitEncrypted = null
        channels.values.forEach(::closeChannel)
        incoming.forEach(::closeChannel)
        channels.clear()
        incoming.clear()
        camera?.close()
        camera = null
        microphone?.dispose()
        audioSource?.dispose()
        microphone = null
        audioSource = null
        publisher.dispose()
        subscriber.dispose()
        senders.clear()
        senderLayers.clear()
        pendingCandidates.clear()
        onTrack = null
        onTrackRemoved = null
        onState = null
        onData = null
        onCandidate = null
    }

    private fun ensureOpen() { check(!closed) { "The media transport has closed." } }
}
