package org.dtelecom.rtc

import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.VideoTrack

enum class RoomConnectionState { DISCONNECTED, CONNECTING, CONNECTED, RECONNECTING }
enum class RoomConnectionQuality { UNKNOWN, POOR, GOOD, EXCELLENT }
enum class RoomTrackSource { CAMERA, MICROPHONE, SCREEN_SHARE, SCREEN_SHARE_AUDIO, UNKNOWN }

data class RoomPublication(
    val id: String, val name: String, val source: RoomTrackSource, val muted: Boolean,
    val videoTrack: VideoTrack?, val audioTrack: AudioTrack?, val encrypted: Boolean = false
)

data class RoomParticipant(
    val id: String, val identity: String, val name: String, val metadata: String,
    val publications: List<RoomPublication>,
    val canPublish: Boolean, val canSubscribe: Boolean, val canPublishData: Boolean,
    val isSpeaking: Boolean = false, val connectionQuality: RoomConnectionQuality = RoomConnectionQuality.UNKNOWN
)

data class RoomState(
    val connectionState: RoomConnectionState = RoomConnectionState.DISCONNECTED,
    val localParticipant: RoomParticipant? = null,
    val participants: List<RoomParticipant> = emptyList(),
    val microphoneEnabled: Boolean = false,
    val cameraEnabled: Boolean = false,
    val screenShareEnabled: Boolean = false,
    val cameraFrontFacing: Boolean = true,
    val connectedUrl: String? = null,
    val lastError: String? = null,
    val name: String = "",
    val metadata: String = "",
    val encryptionWarnings: Map<String, String> = emptyMap()
)

data class RoomDataMessage(val data: ByteArray, val topic: String?, val sender: RoomParticipant?, val reliable: Boolean)

enum class RoomEncryptionStatus { OK, DECRYPTION_FAILED, ENCRYPTION_FAILED, MISSING_KEY, INTERNAL_ERROR, UNPROTECTED }

data class RoomEncryptionEvent(val publicationId: String, val status: RoomEncryptionStatus)
