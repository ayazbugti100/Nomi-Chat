package com.example.webrtc

import com.example.data.websocket.WsEnvelope
import com.example.data.websocket.WsEventType
import org.json.JSONObject

enum class CallMediaType(val wireValue: String, val label: String) {
    VOICE("audio", "Voice call"),
    VIDEO("video", "Video call");

    companion object {
        fun fromWire(raw: String?): CallMediaType {
            return if (raw.equals("video", ignoreCase = true)) VIDEO else VOICE
        }
    }
}

enum class CallDirection {
    OUTGOING,
    INCOMING
}

enum class CallPhase {
    IDLE,
    OUTGOING_RINGING,
    INCOMING_RINGING,
    CONNECTING,
    CONNECTED,
    ENDED
}

data class CallSessionState(
    val callId: String = "",
    val phase: CallPhase = CallPhase.IDLE,
    val mediaType: CallMediaType = CallMediaType.VOICE,
    val direction: CallDirection = CallDirection.OUTGOING,
    val peerContactId: String = "",
    val peerUid: String = "",
    val peerUsername: String = "",
    val peerName: String = "",
    val peerPhotoData: String? = null,
    val isMicMuted: Boolean = false,
    val isSpeakerOn: Boolean = false,
    val isLocalVideoEnabled: Boolean = false,
    val isRemoteVideoEnabled: Boolean = false,
    val isFrontCamera: Boolean = true,
    val connectedAtMs: Long = 0L,
    val statusNote: String = "",
    val endReason: String = "",
    val isMinimized: Boolean = false
) {
    val isActive: Boolean
        get() = phase == CallPhase.OUTGOING_RINGING ||
            phase == CallPhase.INCOMING_RINGING ||
            phase == CallPhase.CONNECTING ||
            phase == CallPhase.CONNECTED
}

data class IceCandidatePayload(
    val sdpMid: String,
    val sdpMLineIndex: Int,
    val candidate: String
)

sealed interface CallSignalEvent {
    val callId: String
    val senderUserId: String
    val senderUsername: String
    val senderDisplayName: String
    val senderPhotoData: String?

    data class Invite(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val mediaType: CallMediaType,
        val sdp: String,
        val sdpType: String
    ) : CallSignalEvent

    data class Offer(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val mediaType: CallMediaType,
        val sdp: String,
        val sdpType: String
    ) : CallSignalEvent

    data class Answer(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val mediaType: CallMediaType,
        val sdp: String,
        val sdpType: String
    ) : CallSignalEvent

    data class Ice(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val ice: IceCandidatePayload
    ) : CallSignalEvent

    data class Reject(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val reason: String
    ) : CallSignalEvent

    data class Busy(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val reason: String
    ) : CallSignalEvent

    data class End(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val reason: String
    ) : CallSignalEvent

    data class MediaState(
        override val callId: String,
        override val senderUserId: String,
        override val senderUsername: String,
        override val senderDisplayName: String,
        override val senderPhotoData: String?,
        val micMuted: Boolean,
        val videoEnabled: Boolean
    ) : CallSignalEvent
}

object WebRtcSignalCodec {
    private fun JSONObject.cleanStr(key: String): String {
        if (isNull(key)) return ""
        val raw = optString(key, "")
        return if (raw.equals("null", ignoreCase = true)) "" else raw.trim()
    }

    private fun normalizeHandle(raw: String): String =
        raw.trim().removePrefix("@").lowercase()

    fun isCallSignalType(type: String): Boolean = when (type) {
        WsEventType.CALL_INVITE,
        WsEventType.CALL_OFFER,
        WsEventType.CALL_ANSWER,
        WsEventType.CALL_ICE_CANDIDATE,
        WsEventType.CALL_REJECT,
        WsEventType.CALL_BUSY,
        WsEventType.CALL_END,
        WsEventType.CALL_MEDIA_STATE -> true
        else -> false
    }

    fun basePayload(
        callId: String,
        mediaType: CallMediaType,
        senderUserId: String,
        senderUsername: String,
        senderDisplayName: String,
        senderPhotoData: String?,
        peerUid: String,
        peerUsername: String
    ): JSONObject {
        val cleanSenderHandle = normalizeHandle(senderUsername)
        val cleanPeerHandle = normalizeHandle(peerUsername)
        val peerTarget = peerUid.trim().ifBlank { cleanPeerHandle }
        return JSONObject().apply {
            put("callId", callId)
            put("callMode", mediaType.wireValue)
            put("senderUserId", senderUserId.trim())
            put("senderUsername", cleanSenderHandle)
            put("senderDisplayName", senderDisplayName.ifBlank { cleanSenderHandle.ifBlank { "Neon User" } })
            if (!senderPhotoData.isNullOrBlank()) {
                put("senderPhotoData", senderPhotoData)
            } else {
                put("senderPhotoData", JSONObject.NULL)
            }
            put("recipientUserId", peerUid.trim())
            put("recipientUsername", cleanPeerHandle)
            put("to", peerTarget)
            put("target", peerTarget)
            put("recipient", cleanPeerHandle.ifBlank { peerTarget })
            put("from", cleanSenderHandle.ifBlank { senderUserId.trim() })
            put("sender", cleanSenderHandle.ifBlank { senderUserId.trim() })
        }
    }

    fun parseIncomingForUser(
        envelope: WsEnvelope,
        selfUserId: String,
        selfUsername: String
    ): CallSignalEvent? {
        if (!isCallSignalType(envelope.type)) return null
        val p = envelope.payload
        val callId = p.cleanStr("callId")
        if (callId.isBlank()) return null

        val senderId = p.cleanStr("senderUserId")
            .ifBlank { p.cleanStr("from") }
            .ifBlank { p.cleanStr("sender") }
            .ifBlank { envelope.userId.trim() }
        val senderHandle = normalizeHandle(
            p.cleanStr("senderUsername")
                .ifBlank { p.cleanStr("from") }
                .ifBlank { p.cleanStr("sender") }
        )
        val senderDisplay = p.cleanStr("senderDisplayName")
            .ifBlank { senderHandle.ifBlank { senderId } }
        val senderPhoto = p.cleanStr("senderPhotoData").takeIf { it.isNotBlank() }

        val recipientId = p.cleanStr("recipientUserId")
            .ifBlank { p.cleanStr("to") }
            .ifBlank { p.cleanStr("target") }
        val recipientHandle = normalizeHandle(
            p.cleanStr("recipientUsername")
                .ifBlank { p.cleanStr("recipient") }
        )

        val normSelfId = normalizeHandle(selfUserId)
        val normSelfHandle = normalizeHandle(selfUsername)
        val normSenderId = normalizeHandle(senderId)
        val normRecipientId = normalizeHandle(recipientId)

        val isFromMe = (selfUserId.isNotBlank() && senderId == selfUserId) ||
            (normSelfId.isNotBlank() && normSenderId == normSelfId) ||
            (normSelfHandle.isNotBlank() && (senderHandle == normSelfHandle || normSenderId == normSelfHandle))
        if (isFromMe) return null

        val hasExplicitRecipient = recipientId.isNotBlank() || recipientHandle.isNotBlank()
        val matchesSelf = !hasExplicitRecipient ||
            (selfUserId.isNotBlank() && recipientId == selfUserId) ||
            (normSelfId.isNotBlank() && (normRecipientId == normSelfId || recipientHandle == normSelfId)) ||
            (normSelfHandle.isNotBlank() && (recipientHandle == normSelfHandle || normRecipientId == normSelfHandle))
        if (!matchesSelf) return null

        val mediaType = CallMediaType.fromWire(p.cleanStr("callMode"))
        return when (envelope.type) {
            WsEventType.CALL_INVITE -> {
                val sdp = p.cleanStr("sdp")
                val sdpType = p.cleanStr("sdpType").ifBlank { "offer" }
                CallSignalEvent.Invite(
                    callId = callId,
                    senderUserId = senderId,
                    senderUsername = senderHandle,
                    senderDisplayName = senderDisplay,
                    senderPhotoData = senderPhoto,
                    mediaType = mediaType,
                    sdp = sdp,
                    sdpType = sdpType
                )
            }
            WsEventType.CALL_OFFER -> {
                val sdp = p.cleanStr("sdp")
                if (sdp.isBlank()) return null
                CallSignalEvent.Offer(
                    callId = callId,
                    senderUserId = senderId,
                    senderUsername = senderHandle,
                    senderDisplayName = senderDisplay,
                    senderPhotoData = senderPhoto,
                    mediaType = mediaType,
                    sdp = sdp,
                    sdpType = p.cleanStr("sdpType").ifBlank { "offer" }
                )
            }
            WsEventType.CALL_ANSWER -> {
                val sdp = p.cleanStr("sdp")
                if (sdp.isBlank()) return null
                CallSignalEvent.Answer(
                    callId = callId,
                    senderUserId = senderId,
                    senderUsername = senderHandle,
                    senderDisplayName = senderDisplay,
                    senderPhotoData = senderPhoto,
                    mediaType = mediaType,
                    sdp = sdp,
                    sdpType = p.cleanStr("sdpType").ifBlank { "answer" }
                )
            }
            WsEventType.CALL_ICE_CANDIDATE -> {
                val cand = p.cleanStr("candidate")
                if (cand.isBlank()) return null
                val sdpMid = p.cleanStr("sdpMid")
                val mLine = p.optInt("sdpMLineIndex", 0)
                CallSignalEvent.Ice(
                    callId = callId,
                    senderUserId = senderId,
                    senderUsername = senderHandle,
                    senderDisplayName = senderDisplay,
                    senderPhotoData = senderPhoto,
                    ice = IceCandidatePayload(
                        sdpMid = sdpMid,
                        sdpMLineIndex = mLine,
                        candidate = cand
                    )
                )
            }
            WsEventType.CALL_REJECT -> CallSignalEvent.Reject(
                callId = callId,
                senderUserId = senderId,
                senderUsername = senderHandle,
                senderDisplayName = senderDisplay,
                senderPhotoData = senderPhoto,
                reason = p.cleanStr("reason").ifBlank { "Declined" }
            )
            WsEventType.CALL_BUSY -> CallSignalEvent.Busy(
                callId = callId,
                senderUserId = senderId,
                senderUsername = senderHandle,
                senderDisplayName = senderDisplay,
                senderPhotoData = senderPhoto,
                reason = p.cleanStr("reason").ifBlank { "Busy on another call" }
            )
            WsEventType.CALL_END -> CallSignalEvent.End(
                callId = callId,
                senderUserId = senderId,
                senderUsername = senderHandle,
                senderDisplayName = senderDisplay,
                senderPhotoData = senderPhoto,
                reason = p.cleanStr("reason").ifBlank { "Call ended" }
            )
            WsEventType.CALL_MEDIA_STATE -> CallSignalEvent.MediaState(
                callId = callId,
                senderUserId = senderId,
                senderUsername = senderHandle,
                senderDisplayName = senderDisplay,
                senderPhotoData = senderPhoto,
                micMuted = p.optBoolean("micMuted", false),
                videoEnabled = p.optBoolean("videoEnabled", false)
            )
            else -> null
        }
    }
}
