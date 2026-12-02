package org.dtelecom.rtc

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.SystemClock
import com.google.protobuf.ByteString
import com.google.protobuf.InvalidProtocolBufferException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import livekit.LivekitModels as Model
import livekit.LivekitRtc as Rtc
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.MediaStreamTrack
import livekit.org.webrtc.PeerConnection.PeerConnectionState
import livekit.org.webrtc.VideoCapturer
import livekit.org.webrtc.VideoTrack

private const val ENCRYPTION_FAILURE = "Media encryption failed. Check the shared room key."

/** One room session. Public operations can be called from any dispatcher. */
class Room(context: Context) {
    private val appContext = context.applicationContext
    private val snapshot = MutableStateFlow(RoomState())
    val state = snapshot.asStateFlow()
    private val messages = MutableSharedFlow<RoomDataMessage>(extraBufferCapacity = 64)
    val dataMessages = messages.asSharedFlow()
    private val cryptorEvents = MutableSharedFlow<RoomEncryptionEvent>(extraBufferCapacity = 64)
    val encryptionEvents = cryptorEvents.asSharedFlow()

    /** Codecs available to the encoder on this device. H.264 availability depends on its MediaCodec implementation. */
    fun supportedVideoCodecs(): List<RoomVideoCodec> {
        val codecs = MediaEngine.get(appContext).factory.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        return RoomVideoCodec.entries.filter { codec -> codecs.any { it.name.equals(codec.name, true) } }
    }

    @Volatile var audioRedEnabled: Boolean = true
    @Volatile var dynacast: Boolean = true
    @Volatile var videoOptions = VideoPublishOptions()
    val audio = RoomAudioSession(appContext) { focused -> active?.media?.setPlayout(focused) }
    internal val viewports = RoomViewports { id, size -> adaptiveSettings(id, size) }
    internal var cameraProvider: ((Context) -> VideoCapturer)? = null
    internal val media: MediaTransport? get() = active?.media
    /** Shared rendering context. Read with the current participant snapshot on the main thread. */
    val eglContext: EglBase.Context? get() = media?.eglContext

    private data class Published(val native: MediaStreamTrack, var info: Model.TrackInfo, val codec: RoomVideoCodec)
    private data class Received(val owner: String, val nativeId: String, val native: MediaStreamTrack)

    private class Session(val endpoints: List<SignalEndpoint>, var token: String, val encryptionKey: String?) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var frontFacing = true
        var screen: ScreenShare? = null
    }

    private data class RemoteKey(val identity: String, val source: Model.TrackSource, val name: String)
    private data class TrackPreference(val subscribed: Boolean = true, val settings: Rtc.UpdateTrackSettings? = null)

    private class Attempt(val session: Session, val endpoint: SignalEndpoint) {
        var socket = SignalConnection(endpoint, session.token)
        var reader: Job? = null
        var heartbeat: Job? = null
        val warnings = mutableMapOf<String, String>()
        val pendingWarnings = mutableMapOf<String, Job>()
        val delayedDecryptionFailures = mutableSetOf<String>()
        var signaling = false
        var subscriberPrimary = true
        var canResume = true
        var pingInterval = 0
        var pingTimeout = 0
        val preferences = mutableMapOf<String, TrackPreference>()
        val restore = mutableMapOf<RemoteKey, TrackPreference>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val ready = CompletableDeferred<Boolean>()
        var media: MediaTransport? = null
        var local = Model.ParticipantInfo.getDefaultInstance()
        val others = linkedMapOf<String, Model.ParticipantInfo>()
        val speaking = mutableSetOf<String>()
        val quality = mutableMapOf<String, RoomConnectionQuality>()
        val published = mutableMapOf<Model.TrackSource, Published>()
        val received = mutableMapOf<String, Received>()
        val acknowledgements = mutableMapOf<String, CompletableDeferred<Model.TrackInfo>>()
        val publishing = Mutex()
        val negotiation = Mutex()
        var answer: CompletableDeferred<Unit>? = null
        var publisherNegotiated = false
        var lastPong = SystemClock.elapsedRealtime()
        var failure: Throwable? = null
        var name = ""
        var metadata = ""
    }

    private var active: Attempt? = null
    private var session: Session? = null

    suspend fun connect(url: String, token: String, fallbackUrls: List<String> = emptyList(), encryptionKey: String? = null) {
        withContext(Dispatchers.Main.immediate) {
            check(session == null) { "Already in a room session." }
            require(token.isNotBlank()) { "A room credential is required." }
            require(encryptionKey == null || encryptionKey.isNotEmpty()) { "Supply a nonempty media encryption key." }
            val current = Session(SignalEndpoint.ranked(url, fallbackUrls), token, encryptionKey)
            session = current
            snapshot.value = RoomState(connectionState = RoomConnectionState.CONNECTING)
            try {
                val attempt = joinRanked(current, current.endpoints, initialJoin = true)
                setConnected(attempt)
            } catch (error: Exception) {
                if (session === current) finish(error)
                throw error
            }
        }
    }

    private suspend fun joinRanked(current: Session, endpoints: List<SignalEndpoint>, initialJoin: Boolean = false): Attempt {
        var tlsRetryAvailable = initialJoin
        for ((index, endpoint) in endpoints.withIndex()) {
            if (session !== current) throw disconnected()
            val attempt = Attempt(current, endpoint)
            active = attempt
            try {
                val join = attempt.socket.join()
                ensureActive(attempt)
                start(attempt, join)
                if (withTimeoutOrNull(15_000) { attempt.ready.await() } != true) {
                    ensureActive(attempt)
                    val error = RoomException("The initial media connection failed.", retryable = true)
                    if (!tlsRetryAvailable || !attempt.canResume) throw error
                    val transport = attempt.media ?: throw error
                    val servers = transport.initialTurnTlsServers()
                    if (servers.isEmpty()) throw error
                    tlsRetryAvailable = false
                    val reason = if (attempt.subscriberPrimary) Model.ReconnectReason.RR_SUBSCRIBER_FAILED
                        else Model.ReconnectReason.RR_PUBLISHER_FAILED
                    stopSignaling(attempt, error)
                    transport.updateIceServers(servers, requireTurnTls = true)
                    resume(attempt, reason)
                }
                ensureActive(attempt)
                return attempt
            } catch (error: Exception) {
                if (active === attempt) release(attempt, error)
                if (session !== current || error !is RoomException || !error.retryable || index == endpoints.lastIndex) throw error
            }
        }
        throw unavailable()
    }

    private fun setConnected(a: Attempt) {
        ensureActive(a)
        snapshot.value = state.value.copy(connectionState = RoomConnectionState.CONNECTED, connectedUrl = a.endpoint.url, lastError = null)
    }

    suspend fun disconnect() {
        withContext(Dispatchers.Main.immediate) {
            active?.let { a ->
                runCatching { a.socket.send(Rtc.SignalRequest.newBuilder().setLeave(Rtc.LeaveRequest.getDefaultInstance())) }
            }
            finish(graceful = true)
        }
    }

    private fun finish(error: Throwable? = null, graceful: Boolean = false) {
        val old = session
        session = null
        old?.scope?.cancel()
        active?.let { release(it, error ?: disconnected(), graceful) }
        old?.screen?.close()
        audio.release()
        viewports.reset()
        snapshot.value = RoomState(lastError = error?.takeUnless { it is CancellationException }?.message)
    }

    private suspend fun start(a: Attempt, join: Rtc.JoinResponse) {
        a.subscriberPrimary = join.subscriberPrimary
        a.canResume = join.clientConfiguration.resumeConnection != Model.ClientConfigSetting.DISABLED
        a.pingInterval = join.pingInterval
        a.pingTimeout = join.pingTimeout
        a.signaling = true
        a.local = join.participant
        a.name = join.room.name
        a.metadata = join.room.metadata
        join.otherParticipantsList.forEach { updateParticipant(a, it) }
        val servers = join.iceServersList.map { MediaIceServer(it.urlsList, it.username, it.credential) }
        val transport = MediaTransport(appContext, servers, join.clientConfiguration.forceRelay == Model.ClientConfigSetting.ENABLED, cameraProvider = cameraProvider, encryptionKey = a.session.encryptionKey)
        a.media = transport
        audio.activate(duplex = false)
        transport.setPlayout(audio.state.value.focused)
        transport.onCandidate = { publisher, json ->
            if (active === a && a.signaling) {
                val target = if (publisher) Rtc.SignalTarget.PUBLISHER else Rtc.SignalTarget.SUBSCRIBER
                try {
                    a.socket.send(Rtc.SignalRequest.newBuilder().setTrickle(Rtc.TrickleRequest.newBuilder().setTarget(target).setCandidateInit(json)))
                } catch (error: RoomException) { fail(a, error) }
            }
        }
        transport.onState = { publisher, value ->
            if (active === a) {
                val primary = publisher != join.subscriberPrimary
                if (value == PeerConnectionState.CONNECTED && primary) a.ready.complete(true)
                if (value == PeerConnectionState.FAILED && a.signaling) {
                    if (!primary || !a.ready.complete(false)) fail(a, unavailable())
                }
            }
        }
        transport.onTrack = { stream, track ->
            if (active === a) {
                val owner = stream.substringBefore('|')
                val id = stream.substringAfter('|', track.id())
                a.received[id] = Received(owner, track.id(), track)
                updateState(a)
            }
        }
        transport.onTrackRemoved = { nativeId ->
            if (active === a) {
                a.received.entries.removeAll { it.value.nativeId == nativeId }
                updateState(a)
            }
        }
        transport.admitEncrypted = { stream, native ->
            val owner = stream.substringBefore('|')
            val id = stream.substringAfter('|', native.id())
            val pub = a.others[owner]?.tracksList?.firstOrNull { it.sid == id }
            val type = if (native is AudioTrack) Model.TrackType.AUDIO else Model.TrackType.VIDEO
            val matches = pub != null && pub.type == type
            val secured = matches && pub?.encryption == Model.Encryption.Type.GCM
            if (matches && !secured && pub?.muted == false && active === a && id !in a.warnings) {
                reportEncryption(a, id, RoomEncryptionStatus.UNPROTECTED)
            }
            secured
        }
        transport.onEncryptionState = { target, state ->
            if (active === a) {
                val id = target.substringAfter('|')
                val sid = a.published.values.firstOrNull { it.native.id() == id }?.info?.sid
                    ?: a.received.entries.firstOrNull { it.value.nativeId == id }?.key ?: id
                val status = when (state) {
                    livekit.org.webrtc.FrameCryptor.FrameCryptionState.OK -> RoomEncryptionStatus.OK
                    livekit.org.webrtc.FrameCryptor.FrameCryptionState.DECRYPTIONFAILED -> RoomEncryptionStatus.DECRYPTION_FAILED
                    livekit.org.webrtc.FrameCryptor.FrameCryptionState.ENCRYPTIONFAILED -> RoomEncryptionStatus.ENCRYPTION_FAILED
                    livekit.org.webrtc.FrameCryptor.FrameCryptionState.MISSINGKEY -> RoomEncryptionStatus.MISSING_KEY
                    livekit.org.webrtc.FrameCryptor.FrameCryptionState.INTERNALERROR -> RoomEncryptionStatus.INTERNAL_ERROR
                    else -> null
                }
                if (status != null) reportEncryption(a, sid, status)
            }
        }
        transport.onData = { if (active === a) receiveData(a, it) }
        updateState(a)
        startReader(a, transport)
        if (!join.subscriberPrimary) negotiate(a, transport)
    }

    private fun startReader(a: Attempt, transport: MediaTransport) {
        val socket = a.socket
        a.lastPong = SystemClock.elapsedRealtime()
        a.reader = a.scope.launch {
            try {
                while (isActive) handle(a, transport, socket.receive())
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (a.socket === socket) fail(a, error) }
        }
        if (a.pingInterval > 0 && a.pingTimeout > 0) a.heartbeat = a.scope.launch {
            try {
                while (isActive) {
                    delay(a.pingInterval * 1000L)
                    if (SystemClock.elapsedRealtime() - a.lastPong > a.pingTimeout * 1000L) throw unavailable()
                    val ping = Rtc.Ping.newBuilder().setTimestamp(System.currentTimeMillis())
                    socket.send(Rtc.SignalRequest.newBuilder().setPingReq(ping))
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { if (a.socket === socket) fail(a, error) }
        }
    }

    private suspend fun handle(a: Attempt, transport: MediaTransport, frame: Rtc.SignalResponse) {
        when (frame.messageCase) {
            Rtc.SignalResponse.MessageCase.OFFER -> {
                val sdp = transport.answerSubscriber(frame.offer.sdp)
                ensureActive(a)
                a.socket.send(Rtc.SignalRequest.newBuilder().setAnswer(description("answer", sdp)))
            }
            Rtc.SignalResponse.MessageCase.ANSWER -> {
                transport.applyPublisher(frame.answer.sdp)
                ensureActive(a)
                a.answer?.complete(Unit)
            }
            Rtc.SignalResponse.MessageCase.TRICKLE ->
                transport.addCandidate(frame.trickle.candidateInit, frame.trickle.target == Rtc.SignalTarget.PUBLISHER)
            Rtc.SignalResponse.MessageCase.UPDATE -> {
                frame.update.participantsList.forEach { updateParticipant(a, it) }
                restoreSubscriptions(a)
                transport.refreshEncryptedReceivers()
                updateState(a)
            }
            Rtc.SignalResponse.MessageCase.SPEAKERS_CHANGED -> updateSpeakers(a, frame.speakersChanged.speakersList, incremental = true)
            Rtc.SignalResponse.MessageCase.CONNECTION_QUALITY -> {
                for (entry in frame.connectionQuality.updatesList) {
                    if (entry.participantSid == a.local.sid || entry.participantSid in a.others) {
                        a.quality[entry.participantSid] = when (entry.quality) {
                            Model.ConnectionQuality.EXCELLENT -> RoomConnectionQuality.EXCELLENT
                            Model.ConnectionQuality.GOOD -> RoomConnectionQuality.GOOD
                            Model.ConnectionQuality.POOR -> RoomConnectionQuality.POOR
                            else -> RoomConnectionQuality.UNKNOWN
                        }
                    }
                }
                updateState(a)
            }
            Rtc.SignalResponse.MessageCase.SUBSCRIBED_QUALITY_UPDATE -> {
                val change = frame.subscribedQualityUpdate
                val published = a.published.values.firstOrNull { it.info.sid == change.trackSid }
                if (dynacast && published != null) {
                    val codec = change.subscribedCodecsList.firstOrNull { it.codec.equals(published.codec.name, true) }
                    val updates = codec?.qualitiesList ?: change.subscribedQualitiesList
                    transport.setPublishingQualities(published.native, updates.associate { it.quality to it.enabled })
                }
            }
            Rtc.SignalResponse.MessageCase.ROOM_UPDATE -> {
                a.name = frame.roomUpdate.room.name
                a.metadata = frame.roomUpdate.room.metadata
                updateState(a)
            }
            Rtc.SignalResponse.MessageCase.TRACK_PUBLISHED -> {
                val ack = frame.trackPublished
                a.acknowledgements[ack.cid]?.complete(ack.track)
            }
            Rtc.SignalResponse.MessageCase.TRACK_UNPUBLISHED -> {
                val sid = frame.trackUnpublished.trackSid
                val publication = a.published.entries.firstOrNull { it.value.info.sid == sid }
                if (publication != null) {
                    a.published.remove(publication.key)
                    transport.unpublish(publication.value.native)
                    if (publication.key == Model.TrackSource.SCREEN_SHARE) {
                        a.session.screen?.close()
                        a.session.screen = null
                    }
                }
                a.local = a.local.toBuilder().clearTracks().addAllTracks(a.local.tracksList.filter { it.sid != sid }).build()
                updateState(a)
            }
            Rtc.SignalResponse.MessageCase.MUTE -> {
                val publication = a.published.values.firstOrNull { it.info.sid == frame.mute.sid }
                if (publication != null) {
                    transport.setCaptureEnabled(publication.native, !frame.mute.muted)
                    publication.info = publication.info.toBuilder().setMuted(frame.mute.muted).build()
                    updateState(a)
                }
            }
            Rtc.SignalResponse.MessageCase.PONG, Rtc.SignalResponse.MessageCase.PONG_RESP -> a.lastPong = SystemClock.elapsedRealtime()
            Rtc.SignalResponse.MessageCase.REFRESH_TOKEN -> if (frame.refreshToken.isNotBlank()) a.session.token = frame.refreshToken
            Rtc.SignalResponse.MessageCase.LEAVE -> fail(a,
                RoomException("The server ended this session (${frame.leave.reason}).", frame.leave.canReconnect), forceRestart = true)
            else -> Unit
        }
    }

    private fun updateParticipant(a: Attempt, info: Model.ParticipantInfo) {
        if (info.sid == a.local.sid) {
            if (info.version.toUInt() >= a.local.version.toUInt()) a.local = info
            return
        }
        val previous = a.others[info.sid]
        if (previous != null && previous.version.toUInt() > info.version.toUInt()) return
        val leaving = info.state == Model.ParticipantInfo.State.DISCONNECTED
        val replaced = a.others.values.filter { it.sid == info.sid || (!leaving && it.identity == info.identity) }
        val liveIds = if (leaving) emptySet() else info.tracksList.map { it.sid }.toSet()
        for (old in replaced) {
            a.others.remove(old.sid)
            if (leaving || old.sid != info.sid) {
                a.speaking.remove(old.sid)
                a.quality.remove(old.sid)
            }
            for (track in old.tracksList) if (track.sid !in liveIds) {
                a.received.remove(track.sid)
                a.preferences.remove(track.sid)
            }
        }
        if (leaving) a.received.entries.removeAll { it.value.owner == info.sid } else a.others[info.sid] = info
    }

    private fun reportEncryption(a: Attempt, id: String, status: RoomEncryptionStatus) {
        cryptorEvents.tryEmit(RoomEncryptionEvent(id, status))
        val remote = a.others.values.firstNotNullOfOrNull { p -> p.tracksList.firstOrNull { it.sid == id } }
        val pub = remote ?: a.published.values.firstOrNull { it.info.sid == id }?.info
        if (status == RoomEncryptionStatus.OK || pub == null) {
            a.delayedDecryptionFailures.remove(id)
            a.pendingWarnings.remove(id)?.cancel()
            if (a.warnings.remove(id) != null) updateState(a)
            return
        }
        if (status == RoomEncryptionStatus.DECRYPTION_FAILED &&
            (remote?.source == Model.TrackSource.MICROPHONE || remote?.source == Model.TrackSource.CAMERA)) {
            a.delayedDecryptionFailures.add(id)
        } else {
            a.delayedDecryptionFailures.remove(id)
            a.pendingWarnings.remove(id)?.cancel()
            if (!pub.muted) {
                a.warnings[id] = if (status == RoomEncryptionStatus.UNPROTECTED)
                    "This track does not use the room’s required media encryption." else ENCRYPTION_FAILURE
            }
        }
        updateState(a)
    }

    private fun updateState(a: Attempt) {
        if (active !== a) return
        fun participant(info: Model.ParticipantInfo, local: Boolean): RoomParticipant {
            val infos = info.tracksList.associateByTo(linkedMapOf()) { it.sid }
            if (local) a.published.values.forEach { infos[it.info.sid] = it.info }
            val publications = infos.values.map { item ->
                val native = if (local) a.published[item.source]?.takeIf { it.info.sid == item.sid }?.native
                    else a.received[item.sid]?.takeIf { it.owner == info.sid }?.native
                val source = when (item.source) {
                    Model.TrackSource.MICROPHONE -> RoomTrackSource.MICROPHONE
                    Model.TrackSource.CAMERA -> RoomTrackSource.CAMERA
                    Model.TrackSource.SCREEN_SHARE -> RoomTrackSource.SCREEN_SHARE
                    Model.TrackSource.SCREEN_SHARE_AUDIO -> RoomTrackSource.SCREEN_SHARE_AUDIO
                    else -> RoomTrackSource.UNKNOWN
                }
                RoomPublication(item.sid, item.name, source, item.muted, native as? VideoTrack, native as? AudioTrack, item.encryption == Model.Encryption.Type.GCM)
            }
            return RoomParticipant(info.sid, info.identity, info.name, info.metadata, publications,
                info.permission.canPublish, info.permission.canSubscribe, info.permission.canPublishData,
                info.sid in a.speaking, a.quality[info.sid] ?: RoomConnectionQuality.UNKNOWN)
        }
        if (a.warnings.isNotEmpty() || a.pendingWarnings.isNotEmpty() || a.delayedDecryptionFailures.isNotEmpty()) {
            val tracks = a.others.values.flatMap { it.tracksList } + a.published.values.map { it.info }
            val activeIds = tracks.filterNot { it.muted }.mapTo(mutableSetOf()) { it.sid }
            a.warnings.keys.retainAll(activeIds)
            a.delayedDecryptionFailures.retainAll(tracks.mapTo(mutableSetOf()) { it.sid })
            for (id in a.pendingWarnings.keys - activeIds) a.pendingWarnings.remove(id)?.cancel()
            // Muting suppresses the message. Unmuting re-arms it if the same cryptor is still failing.
            for (id in a.delayedDecryptionFailures) {
                if (id !in activeIds || id in a.warnings || id in a.pendingWarnings) continue
                a.pendingWarnings[id] = a.scope.launch {
                    delay(1_000)
                    a.pendingWarnings.remove(id)
                    if (active === a && id in a.delayedDecryptionFailures &&
                        a.others.values.any { p -> p.tracksList.any { it.sid == id && !it.muted } }) {
                        a.warnings[id] = ENCRYPTION_FAILURE
                        updateState(a)
                    }
                }
            }
        }
        snapshot.value = state.value.copy(encryptionWarnings = a.warnings.toMap(), localParticipant = participant(a.local, true),
            participants = a.others.values.sortedWith(compareBy({ it.identity }, { it.sid })).map { participant(it, false) },
            microphoneEnabled = a.published[Model.TrackSource.MICROPHONE]?.info?.muted == false,
            cameraEnabled = a.published[Model.TrackSource.CAMERA]?.info?.muted == false,
            screenShareEnabled = a.published[Model.TrackSource.SCREEN_SHARE]?.info?.muted == false,
            cameraFrontFacing = a.media?.frontFacing ?: a.session.frontFacing,
            name = a.name, metadata = a.metadata)
        audio.activate(duplex = snapshot.value.microphoneEnabled)
    }

    private fun updateSpeakers(a: Attempt, speakers: List<Model.SpeakerInfo>, incremental: Boolean) {
        if (!incremental) a.speaking.clear()
        for (speaker in speakers) {
            if (speaker.sid != a.local.sid && speaker.sid !in a.others) continue
            if (!incremental || speaker.active) a.speaking.add(speaker.sid) else a.speaking.remove(speaker.sid)
        }
        updateState(a)
    }

    private fun receiveData(a: Attempt, bytes: ByteArray) {
        val packet = try { Model.DataPacket.parseFrom(bytes) } catch (_: InvalidProtocolBufferException) { return }
        if (packet.hasSpeaker()) updateSpeakers(a, packet.speaker.speakersList, incremental = false)
        if (!packet.hasUser()) return
        val user = packet.user
        val sender = state.value.participants.firstOrNull { it.id == user.participantSid }
        val event = RoomDataMessage(user.payload.toByteArray(), user.topic.takeIf { user.hasTopic() }, sender,
            packet.kind == Model.DataPacket.Kind.RELIABLE)
        a.scope.launch { messages.emit(event) }
    }

    private suspend fun negotiate(a: Attempt, transport: MediaTransport, onlyIfNeeded: Boolean = false, iceRestart: Boolean = false) {
        a.negotiation.withLock {
            ensureActive(a)
            if (onlyIfNeeded && a.publisherNegotiated) return@withLock
            val answer = CompletableDeferred<Unit>()
            a.answer = answer
            try {
                val sdp = transport.publisherOffer(iceRestart)
                ensureActive(a)
                a.socket.send(Rtc.SignalRequest.newBuilder().setOffer(description("offer", sdp)))
                checkDeadline(15_000) { answer.await() }
                ensureActive(a)
                a.publisherNegotiated = true
            } finally { a.answer = null }
        }
    }

    suspend fun setCameraEnabled(enabled: Boolean) = setSource(Model.TrackSource.CAMERA, enabled)
    suspend fun setMicrophoneEnabled(enabled: Boolean) = setSource(Model.TrackSource.MICROPHONE, enabled)

    private suspend fun setSource(source: Model.TrackSource, enabled: Boolean) {
        withContext(Dispatchers.Main.immediate) {
            setSource(connected(), source, enabled)
        }
    }

    private suspend fun setSource(a: Attempt, source: Model.TrackSource, enabled: Boolean, restoreMuted: Boolean = false) {
        val transport = a.media ?: throw disconnected()
        a.publishing.withLock {
            ensureActive(a)
            val existing = a.published[source]
            if (enabled || restoreMuted) {
                val permission = a.local.permission
                if (!permission.canPublish || (permission.canPublishSourcesCount > 0 && source !in permission.canPublishSourcesList))
                    throw RoomException("The room grant does not permit publishing this source.")
            }
            if (existing != null) {
                if (existing.info.muted == enabled) {
                    transport.setCaptureEnabled(existing.native, enabled)
                    existing.info = existing.info.toBuilder().setMuted(!enabled).build()
                    updateState(a)
                    val mute = Rtc.MuteTrackRequest.newBuilder().setSid(existing.info.sid).setMuted(!enabled)
                    try { a.socket.send(Rtc.SignalRequest.newBuilder().setMute(mute)) }
                    catch (error: RoomException) { fail(a, error); throw error }
                }
                return@withLock
            }
            if (!enabled && !restoreMuted) return@withLock
            val audio = source == Model.TrackSource.MICROPHONE
            val screen = source == Model.TrackSource.SCREEN_SHARE
            val native = when {
                audio -> transport.prepareMicrophone()
                screen -> checkNotNull(a.session.screen) { "Screen projection has ended." }.capture.track
                else -> transport.prepareCamera(a.session.frontFacing, startEnabled = !restoreMuted)
            }
            if (restoreMuted) transport.setCaptureEnabled(native, false)
            val cid = native.id()
            val ack = CompletableDeferred<Model.TrackInfo>()
            a.acknowledgements[cid] = ack
            try {
                val request = Rtc.AddTrackRequest.newBuilder().setCid(cid).setName(if (audio) "microphone" else if (screen) "screen" else "camera")
                    .setEncryption(if (a.session.encryptionKey != null) Model.Encryption.Type.GCM else Model.Encryption.Type.NONE)
                    .setDisableRed(audio && (a.session.encryptionKey != null || !audioRedEnabled))
                    .setSource(source).setMuted(restoreMuted).setType(if (audio) Model.TrackType.AUDIO else Model.TrackType.VIDEO)
                val options = videoOptions
                val layers = if (!audio) {
                    val width = if (screen) a.session.screen!!.capture.width else MediaCapture.WIDTH
                    val height = if (screen) a.session.screen!!.capture.height else MediaCapture.HEIGHT
                    PublishLayer.forSource(width, height, screen, options).also { layers ->
                        request.setWidth(width).setHeight(height).addAllLayers(layers.map { it.descriptor(width, height) })
                    }
                } else emptyList()
                a.socket.send(Rtc.SignalRequest.newBuilder().setAddTrack(request))
                val info = checkDeadline(15_000) { ack.await() }
                ensureActive(a)
                if (info.sid.isEmpty()) throw RoomException("Invalid publication acknowledgement.")
                transport.publish(native, layers, options.codec, audioRedEnabled)
                negotiate(a, transport)
                a.published[source] = Published(native, info, options.codec)
                updateState(a)
            } catch (error: Exception) {
                // Once AddTrack was sent, an interrupted negotiation has no reliable rollback on the wire.
                // Close the session so neither side keeps an unconfirmed publication.
                if (active === a) {
                    transport.unpublish(native)
                    if (a.signaling) fail(a, error, forceRestart = true)
                }
                throw error
            } finally { a.acknowledgements.remove(cid) }
        }
    }

    fun screenCaptureIntent(): Intent = appContext.getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent()

    suspend fun startScreenShare(resultCode: Int, data: Intent?) {
        withContext(Dispatchers.Main.immediate) {
            val a = connected()
            val permission = a.local.permission
            check(permission.canPublish && (permission.canPublishSourcesCount == 0 || Model.TrackSource.SCREEN_SHARE in permission.canPublishSourcesList)) {
                "The room grant does not permit screen sharing."
            }
            check(a.session.screen == null) { "Screen sharing is already active." }
            val projection = ScreenShare.start(appContext, resultCode, data) {
                if (session === a.session) a.session.scope.launch { stopScreenShare() }
            }
            try {
                ensureActive(a)
                a.session.screen = projection
                setSource(a, Model.TrackSource.SCREEN_SHARE, true)
            } catch (error: Throwable) {
                if (a.session.screen === projection) a.session.screen = null
                projection.close()
                throw error
            }
        }
    }

    suspend fun stopScreenShare() {
        withContext(Dispatchers.Main.immediate) {
            val current = session ?: return@withContext
            val projection = current.screen ?: return@withContext
            current.screen = null
            try {
                // End capture immediately, even while signaling to remove the publication is delayed.
                projection.stopCapture()
                active?.let { unpublish(it, Model.TrackSource.SCREEN_SHARE) }
            } finally { projection.close() }
        }
    }

    /** Release a camera or microphone completely. A later enable publishes a new track. */
    suspend fun unpublish(source: RoomTrackSource) {
        if (source == RoomTrackSource.SCREEN_SHARE) { stopScreenShare(); return }
        require(source == RoomTrackSource.CAMERA || source == RoomTrackSource.MICROPHONE)
        withContext(Dispatchers.Main.immediate) {
            unpublish(connected(), if (source == RoomTrackSource.CAMERA) Model.TrackSource.CAMERA else Model.TrackSource.MICROPHONE)
        }
    }

    private suspend fun unpublish(a: Attempt, source: Model.TrackSource) {
        a.publishing.withLock {
            if (active !== a) return@withLock
            val old = a.published.remove(source) ?: return@withLock
            a.local = a.local.toBuilder().clearTracks().addAllTracks(a.local.tracksList.filter { it.sid != old.info.sid }).build()
            updateState(a)
            a.media?.let { transport ->
                transport.unpublish(old.native)
                if (a.signaling) {
                    try { negotiate(a, transport) } catch (error: Exception) { fail(a, error, forceRestart = true); throw error }
                }
            }
        }
    }

    /** Native WebRTC statistics for the selected publisher or subscriber connection. */
    suspend fun statistics(publisher: Boolean): livekit.org.webrtc.RTCStatsReport = withContext(Dispatchers.Main.immediate) {
        checkNotNull(connected().media).statistics(publisher)
    }

    suspend fun switchCamera() {
        withContext(Dispatchers.Main.immediate) {
            val a = connected()
            val transport = checkNotNull(a.media)
            transport.switchCamera()
            ensureActive(a)
            a.session.frontFacing = transport.frontFacing ?: a.session.frontFacing
            updateState(a)
        }
    }

    suspend fun send(data: ByteArray, topic: String, reliable: Boolean = true) {
        withContext(Dispatchers.Main.immediate) {
            val a = connected()
            if (!a.local.permission.canPublishData) throw RoomException("The room grant does not permit data publication.")
            val transport = a.media ?: throw disconnected()
            if (!transport.isDataOpen(reliable)) {
                negotiate(a, transport, onlyIfNeeded = true)
                checkDeadline(15_000) {
                    while (!transport.isDataOpen(reliable)) { ensureActive(a); delay(20) }
                }
            }
            val user = Model.UserPacket.newBuilder().setParticipantSid(a.local.sid).setTopic(topic).setPayload(ByteString.copyFrom(data))
            val kind = if (reliable) Model.DataPacket.Kind.RELIABLE else Model.DataPacket.Kind.LOSSY
            transport.send(Model.DataPacket.newBuilder().setKind(kind).setUser(user).build().toByteArray(), reliable)
        }
    }

    private fun connected(): Attempt {
        if (state.value.connectionState != RoomConnectionState.CONNECTED) throw disconnected()
        return active ?: throw disconnected()
    }

    private fun ensureActive(a: Attempt) {
        a.failure?.let { throw it }
        if (active !== a) throw disconnected()
    }

    private fun fail(a: Attempt, error: Throwable, forceRestart: Boolean = false) {
        if (active !== a || !a.signaling) return
        val wasConnected = state.value.connectionState == RoomConnectionState.CONNECTED
        val mayRetry = error is RoomException && error.retryable
        val canResume = a.canResume && !forceRestart && a.answer == null && !a.publishing.isLocked
        if (wasConnected && mayRetry) {
            snapshot.value = state.value.copy(connectionState = RoomConnectionState.RECONNECTING)
        }
        stopSignaling(a, error)
        if (!wasConnected) return
        if (!mayRetry) {
            finish(error)
            return
        }
        a.session.scope.launch {
            try {
                recover(a, canResume)
            } catch (failure: Exception) {
                if (session === a.session) finish(failure)
            }
        }
    }

    private suspend fun recover(old: Attempt, canResume: Boolean) {
        val current = old.session
        if (canResume) {
            try {
                resume(old)
                setConnected(old)
                return
            } catch (error: RoomException) {
                if (!error.retryable) throw error
            }
        }

        val publications = old.published.mapValues { (_, published) -> published.info.muted }
        val preferences = old.restore.toMutableMap()
        val keys = remoteKeys(old)
        for ((sid, preference) in old.preferences) {
            keys[sid]?.let { preferences[it] = preference }
        }
        val ranked = listOf(old.endpoint) + current.endpoints.filter { it.url != old.endpoint.url }
        if (active === old) release(old, unavailable())
        for (backoff in listOf(0L, 300L, 1200L, 2700L, 4800L, 7000L, 7000L, 7000L, 7000L, 7000L)) {
            if (backoff > 0) delay(backoff)
            val next = try { joinRanked(current, ranked) }
                catch (error: RoomException) { if (error.retryable) continue else throw error }
            try {
                next.restore.putAll(preferences)
                restoreSubscriptions(next)
                for ((source, muted) in publications) {
                    if (source != Model.TrackSource.SCREEN_SHARE || current.screen != null)
                        setSource(next, source, enabled = !muted, restoreMuted = muted)
                }
                setConnected(next)
                return
            } catch (error: RoomException) {
                if (active === next) release(next, error)
                if (!error.retryable) throw error
            }
        }
        throw unavailable()
    }

    private suspend fun resume(a: Attempt, reason: Model.ReconnectReason? = null) {
        val transport = a.media ?: throw disconnected()
        val socket = SignalConnection(a.endpoint, a.session.token, a.local.sid, reason)
        a.socket = socket
        a.failure = null
        val first = socket.open()
        ensureActive(a)
        if (first.hasJoin()) throw unavailable()
        a.signaling = true
        transport.prepareForIceRestart()
        if (first.hasReconnect()) {
            val servers = first.reconnect.iceServersList
            if (servers.isNotEmpty()) transport.updateIceServers(servers.map { MediaIceServer(it.urlsList, it.username, it.credential) })
        } else handle(a, transport, first)
        ensureActive(a)

        transport.subscriberDescriptions()?.let { (offer, answer) ->
            val sync = Rtc.SyncState.newBuilder()
                .setOffer(description("offer", offer)).setAnswer(description("answer", answer))
                .setSubscription(Rtc.UpdateSubscription.newBuilder().setSubscribe(false)
                    .addAllTrackSids(a.preferences.filterValues { !it.subscribed }.keys))
            for (pub in a.published.values) {
                sync.addPublishTracks(Rtc.TrackPublishedResponse.newBuilder().setCid(pub.native.id()).setTrack(pub.info))
            }
            for (channel in transport.dataChannels()) {
                if (channel.id >= 0) sync.addDataChannels(Rtc.DataChannelInfo.newBuilder()
                    .setLabel(channel.label).setId(channel.id)
                    .setTarget(if (channel.publisher) Rtc.SignalTarget.PUBLISHER else Rtc.SignalTarget.SUBSCRIBER))
            }
            socket.send(Rtc.SignalRequest.newBuilder().setSyncState(sync))
        }
        startReader(a, transport)
        if (a.publisherNegotiated) negotiate(a, transport, iceRestart = true)
        checkDeadline(15_000) {
            while (!transport.isConnected(publisher = !a.subscriberPrimary)) { ensureActive(a); delay(30) }
        }
        ensureActive(a)
        for (preference in a.preferences.values) {
            preference.settings?.let { socket.send(Rtc.SignalRequest.newBuilder().setTrackSetting(it)) }
        }
    }

    /** Select whether to receive a published remote track. Rooms subscribe to all tracks by default. */
    suspend fun setSubscribed(subscribed: Boolean, publicationId: String) {
        withContext(Dispatchers.Main.immediate) {
            val a = connected()
            requireRemote(a, publicationId)
            val previous = a.preferences[publicationId] ?: TrackPreference()
            val request = Rtc.UpdateSubscription.newBuilder().addTrackSids(publicationId).setSubscribe(subscribed)
            a.socket.send(Rtc.SignalRequest.newBuilder().setSubscription(request))
            a.preferences[publicationId] = previous.copy(subscribed = subscribed)
        }
    }

    /** Set the desired video subscription dimensions. A hidden track can be paused by the server. */
    suspend fun setTrackSettings(publicationId: String, visible: Boolean, width: Int, height: Int) {
        withContext(Dispatchers.Main.immediate) {
            require(width >= 0 && height >= 0) { "Track dimensions must be non-negative." }
            val a = connected()
            requireRemote(a, publicationId)
            val previous = a.preferences[publicationId] ?: TrackPreference()
            val request = Rtc.UpdateTrackSettings.newBuilder().addTrackSids(publicationId)
                .setDisabled(!visible).setWidth(width).setHeight(height).build()
            a.socket.send(Rtc.SignalRequest.newBuilder().setTrackSetting(request))
            a.preferences[publicationId] = previous.copy(settings = request)
        }
    }

    private fun adaptiveSettings(id: String, size: ViewSize) {
        val a = active ?: return
        if (a.others.values.none { p -> p.tracksList.any { it.sid == id } }) return
        val value = Rtc.UpdateTrackSettings.newBuilder().addTrackSids(id)
            .setWidth(size.width).setHeight(size.height).setDisabled(size.width == 0 || size.height == 0).build()
        val old = a.preferences[id] ?: TrackPreference()
        if (old.settings == value) return
        a.preferences[id] = old.copy(settings = value)
        if (a.signaling && state.value.connectionState == RoomConnectionState.CONNECTED) {
            try { a.socket.send(Rtc.SignalRequest.newBuilder().setTrackSetting(value)) }
            catch (error: RoomException) { fail(a, error) }
        }
    }

    private fun requireRemote(a: Attempt, id: String) {
        if (!a.local.permission.canSubscribe) throw RoomException("The room grant does not permit subscriptions.")
        require(a.others.values.any { p -> p.tracksList.any { it.sid == id } }) { "Unknown remote publication." }
    }

    private fun remoteKeys(a: Attempt): Map<String, RemoteKey> = buildMap {
        for (p in a.others.values) {
            val matching = p.tracksList.groupBy { RemoteKey(p.identity, it.source, it.name) }
            for ((key, tracks) in matching) tracks.singleOrNull()?.let { put(it.sid, key) }
        }
    }

    private fun restoreSubscriptions(a: Attempt) {
        if (a.restore.isEmpty()) return
        for ((sid, key) in remoteKeys(a)) {
            val previous = a.restore[key] ?: continue
            if (!previous.subscribed) {
                val request = Rtc.UpdateSubscription.newBuilder().addTrackSids(sid).setSubscribe(false)
                a.socket.send(Rtc.SignalRequest.newBuilder().setSubscription(request))
            }
            val settings = previous.settings?.toBuilder()?.clearTrackSids()?.addTrackSids(sid)?.build()
            settings?.let { a.socket.send(Rtc.SignalRequest.newBuilder().setTrackSetting(it)) }
            a.preferences[sid] = previous.copy(settings = settings)
            a.restore.remove(key)
        }
    }

    private fun stopSignaling(a: Attempt, error: Throwable, graceful: Boolean = false) {
        a.signaling = false
        a.failure = error
        a.reader?.cancel()
        a.heartbeat?.cancel()
        a.socket.close(graceful)
        a.ready.completeExceptionally(error)
        a.answer?.completeExceptionally(error)
        a.acknowledgements.values.toList().forEach { it.completeExceptionally(error) }
    }

    private fun release(a: Attempt, error: Throwable, graceful: Boolean = false) {
        active = null
        stopSignaling(a, error, graceful)
        a.scope.cancel()
        // StateFlow snapshots must stop advertising track handles before their native transport is retired.
        snapshot.value = RoomState(connectionState = state.value.connectionState, connectedUrl = state.value.connectedUrl)
        a.media?.close()
        a.media = null
    }

    private fun description(type: String, sdp: String) = Rtc.SessionDescription.newBuilder().setType(type).setSdp(sdp)

    private suspend fun <T : Any> checkDeadline(milliseconds: Long, block: suspend () -> T): T =
        withTimeoutOrNull(milliseconds) { block() } ?: throw RoomException("The room operation timed out.", retryable = true)
}
