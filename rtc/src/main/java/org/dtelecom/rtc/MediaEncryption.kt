package org.dtelecom.rtc

import android.os.Handler
import android.os.Looper
import livekit.org.webrtc.*

internal data class ReceiverBinding(val kind: String, val publication: String?)
internal data class ReceiverReservation(val sdp: String, val pending: Map<String, ReceiverBinding>)

/** dTelecom's RN M150 receiver contract stages a new audio publication before activating its MID. */
internal fun reserveEncryptedReceivers(sdp: String, existing: Map<String, ReceiverBinding>): ReceiverReservation? {
    val newline = if ("\r\n" in sdp) "\r\n" else "\n"
    val sections = mutableListOf(mutableListOf<String>())
    for (line in sdp.split(newline)) {
        if (line.startsWith("m=")) sections.add(mutableListOf())
        sections.last().add(line)
    }
    val directions = setOf("a=inactive", "a=sendrecv", "a=sendonly", "a=recvonly")
    val sessionDirection = sections.first().firstOrNull { it in directions }
    val mids = mutableSetOf<String>()
    val pending = linkedMapOf<String, ReceiverBinding>()
    for (section in sections.drop(1)) {
        val header = section.first().removePrefix("m=").split(' ')
        val kind = header.first()
        if (kind != "audio" && kind != "video") continue
        val port = header.getOrNull(1)?.substringBefore('/')?.toIntOrNull()
        require(header.size >= 3 && port != null && port in 0..65535) { "Invalid encrypted media offer." }
        if (port == 0 && "a=bundle-only" !in section) continue
        val mid = section.filter { it.startsWith("a=mid:") }.singleOrNull()?.removePrefix("a=mid:")
        val direction = section.filter { it in directions }
        require(!mid.isNullOrEmpty() && mid.none { it.isWhitespace() } && mids.add(mid) && direction.size <= 1) {
            "Encrypted media requires unique MIDs and directions."
        }
        val active = (direction.firstOrNull() ?: sessionDirection) !in setOf("a=inactive","a=recvonly")
        val publication = if (kind == "audio" && active) audioPublication(section) else null
        val old = existing[mid]
        if (old != null && old.kind == kind && (!active || old.publication == publication)) continue
        pending[mid] = ReceiverBinding(kind, publication)
        if (direction.isEmpty()) section.add(1, "a=inactive") else section[section.indexOf(direction.first())] = "a=inactive"
    }
    return if (pending.isEmpty()) null else ReceiverReservation(sections.flatten().joinToString(newline), pending)
}

private fun audioPublication(section: List<String>): String? {
    val msids = section.filter { it.startsWith("a=msid:") }.map { it.removePrefix("a=msid:") }.ifEmpty {
        section.mapNotNull { SSRC_MSID.matchEntire(it)?.groupValues?.get(1) }
    }.map { it.trim().split(WHITESPACE) }
    val packed = msids.mapNotNull { it.firstOrNull()?.takeIf { stream -> '|' in stream } }.toSet()
    val ids = packed.ifEmpty { msids.mapNotNull { it.getOrNull(1) }.toSet() }
    require(ids.size <= 1) { "Conflicting audio publication IDs in the encrypted offer." }
    return ids.firstOrNull()
}
private val SSRC_MSID = Regex("""a=ssrc:\d+\s+msid:(.+)""")
private val WHITESPACE = Regex("""\s+""")

/** All maps and native lifetime changes are confined to the main dispatcher. */
internal class MediaEncryption(private val factory: PeerConnectionFactory, key: String) {
    private val main = Handler(Looper.getMainLooper())
    private val provider = FrameCryptorFactory.createFrameCryptorKeyProvider(true,
        "LKFrameEncryptionKey".toByteArray(Charsets.UTF_8), 8, byteArrayOf(), 0, 16, true,
        FrameCryptorKeyDerivationAlgorithm.PBKDF2, 128)
    private data class Receiver(val id: String, val binding: ReceiverBinding, val cryptor: FrameCryptor)
    private val receivers = mutableMapOf<String, Receiver>()
    private val senders = mutableMapOf<String, FrameCryptor>()
    private val streams = mutableMapOf<String, String>()
    var onState: ((String, FrameCryptor.FrameCryptionState) -> Unit)? = null

    init {
        val bytes = key.toByteArray(Charsets.UTF_8)
        try { check(provider.setSharedKey(0, bytes)) { "Could not install the media encryption key." } }
        catch (failure: Throwable) { provider.dispose(); throw failure }
        finally { bytes.fill(0) }
    }

    suspend fun prepare(offer: String, peer: PeerConnection, applyInactive: suspend (String) -> Unit) {
        val existing = mutableMapOf<String, ReceiverBinding>()
        for (transceiver in peer.transceivers) {
            val entry = receivers[transceiver.mid] ?: continue
            if (!transceiver.isStopped && entry.id == transceiver.receiver.id()) existing[transceiver.mid] = entry.binding
        }
        val reservation = reserveEncryptedReceivers(offer, existing) ?: return
        applyInactive(reservation.sdp)
        val reserved = peer.transceivers.filterNot { it.isStopped }.associateBy { it.mid }
        for ((mid, binding) in reservation.pending) {
            val receiver = checkNotNull(reserved[mid]?.receiver) { "Missing reserved receiver." }
            val track = checkNotNull(receiver.track()) { "Missing encrypted receiver track." }
            check(track.kind() == binding.kind) { "Unexpected encrypted receiver kind." }
            // Audio playout must wait for the matching GCM publication metadata as well as the cryptor.
            check(track.setEnabled(false)) { "Could not hold the reserved receiver." }
            val id = receiver.id()
            val participant = "receiver/$id"
            receivers.remove(mid)?.let { old ->
                old.cryptor.dispose()
                val key = provider.exportSharedKey(0)
                try { check(key.isNotEmpty() && provider.setKey(participant, 0, key)) { "Could not reset the encrypted receiver." } }
                finally { key.fill(0) }
            }
            val crypto = FrameCryptorFactory.createFrameCryptorForRtpReceiver(factory, receiver, participant,
                FrameCryptorAlgorithm.AES_GCM, provider)
            receivers[mid] = Receiver(id, binding, crypto)
            crypto.setObserver { _, state -> main.post {
                if (receivers[mid]?.cryptor === crypto) {
                    val stream = binding.publication ?: streams[id]
                    if (stream != null) onState?.invoke(stream, state)
                }
            } }
            crypto.setEnabled(true)
        }
    }

    fun protectSender(transceiver: RtpTransceiver, track: MediaStreamTrack) {
        val id = track.id()
        val crypto = FrameCryptorFactory.createFrameCryptorForRtpSender(factory, transceiver.sender,
            "sender/$id", FrameCryptorAlgorithm.AES_GCM, provider)
        senders[id] = crypto
        crypto.setObserver { _, state -> main.post { if (senders[id] === crypto) onState?.invoke(id, state) } }
        crypto.setEnabled(true)
        check(transceiver.setDirection(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY)) { "Could not activate encrypted sender." }
    }

    fun observe(receiverId: String, stream: String) { streams[receiverId] = stream }
    fun prepared(id: String, stream: String, track: MediaStreamTrack) = receivers.values.any {
        it.id == id && it.binding.kind == track.kind() && (it.binding.publication == null ||
            it.binding.publication == stream || it.binding.publication == track.id())
    }

    fun releaseSender(id: String) { senders.remove(id)?.dispose() }
    fun close() {
        onState = null
        senders.values.forEach { it.dispose() }
        receivers.values.forEach { it.cryptor.dispose() }
        senders.clear()
        receivers.clear()
        streams.clear()
        provider.dispose()
    }
}
