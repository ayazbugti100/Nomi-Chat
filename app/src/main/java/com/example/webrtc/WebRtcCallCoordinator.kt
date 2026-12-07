package com.example.webrtc

import android.util.Log
import com.example.data.model.ChatThread
import com.example.data.model.UserProfile
import com.example.data.websocket.NeonWebSocketManager
import com.example.data.websocket.WsEventType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.webrtc.SurfaceViewRenderer
import java.util.UUID

fun interface CallSignalSender {
    suspend fun sendSignal(
        eventType: String,
        userId: String,
        payload: JSONObject
    ): Boolean
}

class WebRtcCallCoordinator(
    private val scope: CoroutineScope,
    private val currentUserId: String,
    private val profileProvider: () -> UserProfile?,
    private val threadLookupByPeer: (uid: String, username: String) -> ChatThread?,
    private val signalSender: CallSignalSender,
    private val mediaEngineFactory: () -> WebRtcMediaEngine,
    private val onCallSummaryLogged: (contactId: String, mediaType: CallMediaType, durationSec: Long, direction: CallDirection, outcomeText: String) -> Unit
) {
    constructor(
        scope: CoroutineScope,
        currentUserId: String,
        wsManager: NeonWebSocketManager,
        profileProvider: () -> UserProfile?,
        threadLookupByPeer: (uid: String, username: String) -> ChatThread?,
        mediaEngineFactory: () -> WebRtcMediaEngine,
        onCallSummaryLogged: (contactId: String, mediaType: CallMediaType, durationSec: Long, direction: CallDirection, outcomeText: String) -> Unit
    ) : this(
        scope = scope,
        currentUserId = currentUserId,
        profileProvider = profileProvider,
        threadLookupByPeer = threadLookupByPeer,
        signalSender = CallSignalSender { eventType, userId, payload ->
            wsManager.sendOrQueue(
                eventType = eventType,
                userId = userId,
                payload = payload
            )
        },
        mediaEngineFactory = mediaEngineFactory,
        onCallSummaryLogged = onCallSummaryLogged
    )

    private val _callState = MutableStateFlow(CallSessionState())
    val callState: StateFlow<CallSessionState> = _callState.asStateFlow()

    @Volatile
    private var mediaEngine: WebRtcMediaEngine? = null

    private var pendingOfferSdp: String = ""
    private var pendingOfferType: String = "offer"
    private val preAcceptIceBuffer = mutableListOf<IceCandidatePayload>()
    private var activeFanOutTargets: List<ChatThread> = emptyList()
    private var ringTimeoutJob: Job? = null
    private var statusClearJob: Job? = null

    val eglBaseContext
        get() = mediaEngine?.eglBaseContext

    fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        mediaEngine?.attachLocalRenderer(renderer)
    }

    fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        mediaEngine?.detachLocalRenderer(renderer)
    }

    fun attachRemoteRenderer(renderer: SurfaceViewRenderer) {
        mediaEngine?.attachRemoteRenderer(renderer)
    }

    fun detachRemoteRenderer(renderer: SurfaceViewRenderer) {
        mediaEngine?.detachRemoteRenderer(renderer)
    }

    fun startOutgoingCall(contact: ChatThread, mediaType: CallMediaType) {
        startOutgoingBroadcastCall(listOf(contact), mediaType)
    }

    fun startOutgoingBroadcastCall(targets: List<ChatThread>, mediaType: CallMediaType) {
        if (_callState.value.isActive) return
        val validTargets = targets
            .filter { !it.isBanned && !it.blocked }
            .distinctBy { it.id }
        if (validTargets.isEmpty()) return

        val primary = validTargets.first()
        val callId = "call_${UUID.randomUUID().toString().take(12)}"
        val isVideo = mediaType == CallMediaType.VIDEO
        pendingOfferSdp = ""
        pendingOfferType = "offer"
        preAcceptIceBuffer.clear()
        activeFanOutTargets = validTargets
        ringTimeoutJob?.cancel()

        val displayPeerName = if (validTargets.size > 1) {
            "${primary.name} (+${validTargets.size - 1})"
        } else {
            primary.name
        }

        _callState.value = CallSessionState(
            callId = callId,
            phase = CallPhase.OUTGOING_RINGING,
            mediaType = mediaType,
            direction = CallDirection.OUTGOING,
            peerContactId = primary.id,
            peerUid = primary.peerUid,
            peerUsername = primary.username,
            peerName = displayPeerName,
            peerPhotoData = primary.photoData,
            isMicMuted = false,
            isSpeakerOn = isVideo,
            isLocalVideoEnabled = isVideo,
            isRemoteVideoEnabled = false,
            isFrontCamera = true,
            statusNote = if (validTargets.size > 1) {
                "Calling ${validTargets.size} selected recipients…"
            } else if (isVideo) {
                "Starting encrypted video…"
            } else {
                "Ringing…"
            }
        )

        val engine = try {
            getOrCreateMediaEngine()
        } catch (t: Throwable) {
            finishCallLocally(
                reason = t.localizedMessage ?: "Unable to initialize call audio/video",
                logToHistory = false
            )
            return
        }
        scope.launch {
            val prep = try {
                engine.prepareSession(
                    isVideo = isVideo,
                    callbacks = createEngineCallbacks(callId)
                )
            } catch (t: Throwable) {
                Result.failure(t)
            }
            if (prep.isFailure) {
                finishCallLocally(
                    reason = prep.exceptionOrNull()?.localizedMessage ?: "Unable to start call audio/video",
                    logToHistory = false
                )
                return@launch
            }
            val offerSdp = try {
                engine.createOfferSdp()
            } catch (t: Throwable) {
                Result.failure(t)
            }.getOrElse { err ->
                finishCallLocally(
                    reason = err.localizedMessage ?: "Failed to create WebRTC offer",
                    logToHistory = false
                )
                return@launch
            }
            if (_callState.value.callId != callId || !_callState.value.isActive) return@launch

            for (target in validTargets) {
                val targetPeerUid = target.peerUid.ifBlank {
                    if (target.threadType == "group") target.id else ""
                }
                val payload = buildBasePayload(
                    callId = callId,
                    mediaType = mediaType,
                    peerUid = targetPeerUid,
                    peerUsername = target.username
                ).apply {
                    put("sdp", offerSdp)
                    put("sdpType", "offer")
                    put("contactId", target.id)
                    put("threadType", target.threadType)
                    put("threadName", target.name)
                    if (validTargets.size > 1) {
                        put("isBroadcastCall", true)
                        put("broadcastCount", validTargets.size)
                    }
                }
                signalSender.sendSignal(WsEventType.CALL_INVITE, currentUserId, payload)
            }
            startOutgoingRingTimeout(callId)
        }
    }

    fun acceptIncomingCall() {
        val current = _callState.value
        if (current.phase != CallPhase.INCOMING_RINGING || current.callId.isBlank()) return
        val callId = current.callId
        val isVideo = current.mediaType == CallMediaType.VIDEO
        ringTimeoutJob?.cancel()

        _callState.update {
            it.copy(
                phase = CallPhase.CONNECTING,
                isSpeakerOn = isVideo,
                isLocalVideoEnabled = isVideo,
                statusNote = "Connecting WebRTC…"
            )
        }

        val offerSdp = pendingOfferSdp
        val offerType = pendingOfferType.ifBlank { "offer" }
        val bufferedCandidates = preAcceptIceBuffer.toList()
        preAcceptIceBuffer.clear()

        val engine = getOrCreateMediaEngine()
        scope.launch {
            val prep = engine.prepareSession(
                isVideo = isVideo,
                callbacks = createEngineCallbacks(callId)
            )
            if (prep.isFailure) {
                sendTerminalSignal(WsEventType.CALL_REJECT, current, "media_error")
                finishCallLocally(
                    reason = prep.exceptionOrNull()?.localizedMessage ?: "Microphone/camera unavailable",
                    logToHistory = false
                )
                return@launch
            }

            if (offerSdp.isNotBlank()) {
                val answerSdp = engine.applyRemoteOfferAndCreateAnswer(offerSdp, offerType)
                    .getOrElse { err ->
                        sendTerminalSignal(WsEventType.CALL_END, current, "sdp_error")
                        finishCallLocally(
                            reason = err.localizedMessage ?: "Call negotiation failed",
                            logToHistory = false
                        )
                        return@launch
                    }
                bufferedCandidates.forEach { cand -> engine.addRemoteIceCandidate(cand) }

                if (_callState.value.callId != callId || !_callState.value.isActive) return@launch
                val payload = buildBasePayload(
                    callId = callId,
                    mediaType = current.mediaType,
                    peerUid = current.peerUid,
                    peerUsername = current.peerUsername
                ).apply {
                    put("sdp", answerSdp)
                    put("sdpType", "answer")
                }
                signalSender.sendSignal(WsEventType.CALL_ANSWER, currentUserId, payload)
            } else {
                bufferedCandidates.forEach { cand -> engine.addRemoteIceCandidate(cand) }
            }
        }
    }

    fun declineIncomingCall() {
        val current = _callState.value
        if (current.phase != CallPhase.INCOMING_RINGING) return
        ringTimeoutJob?.cancel()
        scope.launch {
            sendTerminalSignal(WsEventType.CALL_REJECT, current, "declined")
        }
        finishCallLocally(reason = "Declined", logToHistory = false)
    }

    fun endActiveCall() {
        val current = _callState.value
        if (!current.isActive) return
        ringTimeoutJob?.cancel()
        val reason = if (current.phase == CallPhase.OUTGOING_RINGING) "cancelled" else "hangup"
        scope.launch {
            sendTerminalSignal(WsEventType.CALL_END, current, reason)
        }
        finishCallLocally(
            reason = if (reason == "cancelled") "Call cancelled" else "Call ended",
            logToHistory = true
        )
    }

    fun toggleMicMute() {
        val current = _callState.value
        if (!current.isActive) return
        val nextMuted = !current.isMicMuted
        mediaEngine?.setMicMuted(nextMuted)
        _callState.update {
            it.copy(
                isMicMuted = nextMuted,
                statusNote = if (nextMuted) "Microphone muted" else "Microphone unmuted"
            )
        }
        scheduleTransientNoteClear()
        sendMediaStateUpdate(current.copy(isMicMuted = nextMuted))
    }

    fun toggleSpeakerphone() {
        val current = _callState.value
        if (!current.isActive) return
        val nextSpeaker = !current.isSpeakerOn
        mediaEngine?.setSpeakerphone(nextSpeaker)
        _callState.update {
            it.copy(
                isSpeakerOn = nextSpeaker,
                statusNote = if (nextSpeaker) "Speakerphone on" else "Earpiece audio"
            )
        }
        scheduleTransientNoteClear()
    }

    fun toggleLocalVideo() {
        val current = _callState.value
        if (!current.isActive) return
        val nextVideo = !current.isLocalVideoEnabled
        val engine = mediaEngine ?: return
        scope.launch {
            val renegotiateNeeded = engine.setLocalVideoEnabled(nextVideo).getOrElse { err ->
                _callState.update {
                    it.copy(statusNote = err.localizedMessage ?: "Camera unavailable")
                }
                scheduleTransientNoteClear()
                return@launch
            }
            val nextType = if (nextVideo || current.isRemoteVideoEnabled) CallMediaType.VIDEO else current.mediaType
            _callState.update {
                it.copy(
                    isLocalVideoEnabled = nextVideo,
                    mediaType = nextType,
                    isSpeakerOn = if (nextVideo) true else it.isSpeakerOn,
                    statusNote = if (nextVideo) "Camera on" else "Camera off"
                )
            }
            if (nextVideo && !current.isSpeakerOn) {
                engine.setSpeakerphone(true)
            }
            scheduleTransientNoteClear()
            val updated = _callState.value
            sendMediaStateUpdate(updated)

            if (renegotiateNeeded && (updated.phase == CallPhase.CONNECTED || updated.phase == CallPhase.CONNECTING)) {
                engine.createOfferSdp().onSuccess { offerSdp ->
                    val payload = buildBasePayload(
                        callId = updated.callId,
                        mediaType = CallMediaType.VIDEO,
                        peerUid = updated.peerUid,
                        peerUsername = updated.peerUsername
                    ).apply {
                        put("sdp", offerSdp)
                        put("sdpType", "offer")
                    }
                    signalSender.sendSignal(WsEventType.CALL_OFFER, currentUserId, payload)
                }
            }
        }
    }

    fun switchCamera() {
        val current = _callState.value
        if (!current.isActive || !current.isLocalVideoEnabled) return
        mediaEngine?.switchCamera { isFront ->
            _callState.update {
                it.copy(
                    isFrontCamera = isFront,
                    statusNote = if (isFront) "Front camera" else "Back camera"
                )
            }
            scheduleTransientNoteClear()
        }
    }

    fun setMinimized(minimized: Boolean) {
        if (!_callState.value.isActive) return
        _callState.update { it.copy(isMinimized = minimized) }
    }

    fun handleSignalEvent(signal: CallSignalEvent) {
        when (signal) {
            is CallSignalEvent.Invite -> handleIncomingInviteOrOffer(
                callId = signal.callId,
                senderUserId = signal.senderUserId,
                senderUsername = signal.senderUsername,
                senderDisplayName = signal.senderDisplayName,
                senderPhotoData = signal.senderPhotoData,
                mediaType = signal.mediaType,
                sdp = signal.sdp,
                sdpType = signal.sdpType
            )
            is CallSignalEvent.Offer -> {
                val active = _callState.value
                if (active.isActive && active.callId == signal.callId) {
                    // Mid-call renegotiation (e.g. peer enabled video)
                    val engine = mediaEngine ?: return
                    scope.launch {
                        engine.applyRemoteOfferAndCreateAnswer(signal.sdp, signal.sdpType)
                            .onSuccess { answerSdp ->
                                val payload = buildBasePayload(
                                    callId = active.callId,
                                    mediaType = signal.mediaType,
                                    peerUid = active.peerUid,
                                    peerUsername = active.peerUsername
                                ).apply {
                                    put("sdp", answerSdp)
                                    put("sdpType", "answer")
                                }
                                signalSender.sendSignal(WsEventType.CALL_ANSWER, currentUserId, payload)
                            }
                    }
                    if (signal.mediaType == CallMediaType.VIDEO) {
                        _callState.update { it.copy(mediaType = CallMediaType.VIDEO, isRemoteVideoEnabled = true) }
                    }
                } else {
                    handleIncomingInviteOrOffer(
                        callId = signal.callId,
                        senderUserId = signal.senderUserId,
                        senderUsername = signal.senderUsername,
                        senderDisplayName = signal.senderDisplayName,
                        senderPhotoData = signal.senderPhotoData,
                        mediaType = signal.mediaType,
                        sdp = signal.sdp,
                        sdpType = signal.sdpType
                    )
                }
            }
            is CallSignalEvent.Answer -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                ringTimeoutJob?.cancel()
                val engine = mediaEngine ?: return
                _callState.update {
                    it.copy(
                        phase = CallPhase.CONNECTING,
                        statusNote = "Connecting WebRTC…"
                    )
                }
                scope.launch {
                    engine.applyRemoteAnswer(signal.sdp, signal.sdpType)
                        .onFailure { err ->
                            Log.w(TAG, "applyRemoteAnswer failed: ${err.message}")
                            finishCallLocally(
                                reason = "Connection setup failed",
                                logToHistory = false
                            )
                        }
                }
            }
            is CallSignalEvent.Ice -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                val engine = mediaEngine
                if (active.phase == CallPhase.INCOMING_RINGING || engine == null) {
                    preAcceptIceBuffer.add(signal.ice)
                } else {
                    scope.launch {
                        engine.addRemoteIceCandidate(signal.ice)
                    }
                }
            }
            is CallSignalEvent.MediaState -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                _callState.update {
                    it.copy(
                        isRemoteVideoEnabled = signal.videoEnabled,
                        mediaType = if (signal.videoEnabled) CallMediaType.VIDEO else it.mediaType,
                        statusNote = when {
                            signal.micMuted -> "${it.peerName} muted audio"
                            signal.videoEnabled -> "${it.peerName} turned video on"
                            else -> ""
                        }
                    )
                }
                scheduleTransientNoteClear()
            }
            is CallSignalEvent.Reject -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                ringTimeoutJob?.cancel()
                finishCallLocally(
                    reason = "Call declined",
                    logToHistory = active.direction == CallDirection.OUTGOING
                )
            }
            is CallSignalEvent.Busy -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                ringTimeoutJob?.cancel()
                finishCallLocally(
                    reason = "User is busy on another call",
                    logToHistory = active.direction == CallDirection.OUTGOING
                )
            }
            is CallSignalEvent.End -> {
                val active = _callState.value
                if (!active.isActive || active.callId != signal.callId) return
                ringTimeoutJob?.cancel()
                finishCallLocally(
                    reason = if (active.phase == CallPhase.CONNECTED) "Call ended" else "Missed call",
                    logToHistory = active.direction == CallDirection.OUTGOING
                )
            }
        }
    }

    fun resetForLogout() {
        ringTimeoutJob?.cancel()
        statusClearJob?.cancel()
        pendingOfferSdp = ""
        preAcceptIceBuffer.clear()
        activeFanOutTargets = emptyList()
        runCatching { mediaEngine?.closeSession() }
        mediaEngine = null
        _callState.value = CallSessionState()
    }

    private fun handleIncomingInviteOrOffer(
        callId: String,
        senderUserId: String,
        senderUsername: String,
        senderDisplayName: String,
        senderPhotoData: String?,
        mediaType: CallMediaType,
        sdp: String,
        sdpType: String
    ) {
        val active = _callState.value
        if (active.isActive && active.callId != callId) {
            scope.launch {
                val payload = buildBasePayload(
                    callId = callId,
                    mediaType = mediaType,
                    peerUid = senderUserId,
                    peerUsername = senderUsername
                ).apply { put("reason", "busy") }
                signalSender.sendSignal(WsEventType.CALL_BUSY, currentUserId, payload)
            }
            return
        }
        if (active.isActive && active.callId == callId) {
            if (sdp.isNotBlank()) {
                pendingOfferSdp = sdp
                pendingOfferType = sdpType
            }
            return
        }

        val matchedThread = threadLookupByPeer(senderUserId, senderUsername)
        if (matchedThread?.blocked == true || matchedThread?.isBanned == true) {
            scope.launch {
                val payload = buildBasePayload(
                    callId = callId,
                    mediaType = mediaType,
                    peerUid = senderUserId,
                    peerUsername = senderUsername
                ).apply { put("reason", "blocked") }
                signalSender.sendSignal(WsEventType.CALL_REJECT, currentUserId, payload)
            }
            return
        }

        pendingOfferSdp = sdp
        pendingOfferType = sdpType.ifBlank { "offer" }
        preAcceptIceBuffer.clear()
        ringTimeoutJob?.cancel()

        val peerName = matchedThread?.name?.takeIf { it.isNotBlank() }
            ?: senderDisplayName.ifBlank { senderUsername.ifBlank { "Neon User" } }
        val peerPhoto = matchedThread?.photoData ?: senderPhotoData
        val peerHandle = matchedThread?.username?.ifBlank { senderUsername } ?: senderUsername
        val peerUid = matchedThread?.peerUid?.ifBlank { senderUserId } ?: senderUserId

        _callState.value = CallSessionState(
            callId = callId,
            phase = CallPhase.INCOMING_RINGING,
            mediaType = mediaType,
            direction = CallDirection.INCOMING,
            peerContactId = matchedThread?.id.orEmpty(),
            peerUid = peerUid,
            peerUsername = peerHandle,
            peerName = peerName,
            peerPhotoData = peerPhoto,
            isMicMuted = false,
            isSpeakerOn = mediaType == CallMediaType.VIDEO,
            isLocalVideoEnabled = false,
            isRemoteVideoEnabled = mediaType == CallMediaType.VIDEO,
            statusNote = if (mediaType == CallMediaType.VIDEO) {
                "Incoming WebRTC video call…"
            } else {
                "Incoming WebRTC voice call…"
            }
        )
    }

    private fun startOutgoingRingTimeout(callId: String) {
        ringTimeoutJob?.cancel()
        ringTimeoutJob = scope.launch {
            delay(OUTGOING_RING_TIMEOUT_MS)
            val current = _callState.value
            if (current.callId == callId && current.phase == CallPhase.OUTGOING_RINGING) {
                sendTerminalSignal(WsEventType.CALL_END, current, "no_answer")
                finishCallLocally(reason = "No answer", logToHistory = true)
            }
        }
    }

    private fun finishCallLocally(reason: String, logToHistory: Boolean) {
        val finished = _callState.value
        val fanOutTargetsSnapshot = activeFanOutTargets
        activeFanOutTargets = emptyList()
        ringTimeoutJob?.cancel()
        pendingOfferSdp = ""
        preAcceptIceBuffer.clear()

        val durationSec = if (finished.connectedAtMs > 0L) {
            ((System.currentTimeMillis() - finished.connectedAtMs) / 1000L).coerceAtLeast(1L)
        } else {
            0L
        }
        val shouldLog = logToHistory &&
            finished.direction == CallDirection.OUTGOING &&
            (fanOutTargetsSnapshot.isNotEmpty() || finished.peerContactId.isNotBlank())
        if (shouldLog) {
            val summary = formatCallHistoryLabel(finished.mediaType, durationSec, reason)
            val targetIds = if (fanOutTargetsSnapshot.isNotEmpty()) {
                fanOutTargetsSnapshot.map { it.id }.filter { it.isNotBlank() }.distinct()
            } else {
                listOf(finished.peerContactId)
            }
            for (targetContactId in targetIds) {
                onCallSummaryLogged(
                    targetContactId,
                    finished.mediaType,
                    durationSec,
                    finished.direction,
                    summary
                )
            }
        }

        runCatching { mediaEngine?.closeSession() }
        mediaEngine = null
        _callState.value = CallSessionState(
            phase = CallPhase.IDLE,
            endReason = reason
        )
    }

    private fun formatCallHistoryLabel(
        mediaType: CallMediaType,
        durationSec: Long,
        reason: String
    ): String {
        val prefix = if (mediaType == CallMediaType.VIDEO) "📹 Video call" else "📞 Voice call"
        return when {
            durationSec > 0L -> {
                val mins = durationSec / 60L
                val secs = durationSec % 60L
                "$prefix • ${"%02d:%02d".format(mins, secs)}"
            }
            reason.contains("declined", ignoreCase = true) -> "$prefix (Declined)"
            reason.contains("busy", ignoreCase = true) -> "$prefix (Busy)"
            reason.contains("no answer", ignoreCase = true) -> "$prefix (No answer)"
            else -> prefix
        }
    }

    private suspend fun sendTerminalSignal(
        eventType: String,
        state: CallSessionState,
        reason: String
    ) {
        if (state.callId.isBlank()) return
        val targets = activeFanOutTargets
        if (targets.size > 1) {
            for (target in targets) {
                val targetPeerUid = target.peerUid.ifBlank {
                    if (target.threadType == "group") target.id else ""
                }
                val payload = buildBasePayload(
                    callId = state.callId,
                    mediaType = state.mediaType,
                    peerUid = targetPeerUid,
                    peerUsername = target.username
                ).apply {
                    put("reason", reason)
                    put("contactId", target.id)
                    put("threadType", target.threadType)
                }
                signalSender.sendSignal(eventType, currentUserId, payload)
            }
        } else {
            val payload = buildBasePayload(
                callId = state.callId,
                mediaType = state.mediaType,
                peerUid = state.peerUid,
                peerUsername = state.peerUsername
            ).apply {
                put("reason", reason)
            }
            signalSender.sendSignal(eventType, currentUserId, payload)
        }
    }

    private fun sendMediaStateUpdate(state: CallSessionState) {
        if (state.callId.isBlank()) return
        scope.launch {
            val payload = buildBasePayload(
                callId = state.callId,
                mediaType = state.mediaType,
                peerUid = state.peerUid,
                peerUsername = state.peerUsername
            ).apply {
                put("micMuted", state.isMicMuted)
                put("videoEnabled", state.isLocalVideoEnabled)
            }
            signalSender.sendSignal(WsEventType.CALL_MEDIA_STATE, currentUserId, payload)
        }
    }

    private fun buildBasePayload(
        callId: String,
        mediaType: CallMediaType,
        peerUid: String,
        peerUsername: String
    ): JSONObject {
        val profile = profileProvider()
        return WebRtcSignalCodec.basePayload(
            callId = callId,
            mediaType = mediaType,
            senderUserId = currentUserId,
            senderUsername = profile?.username.orEmpty(),
            senderDisplayName = profile?.displayName.orEmpty(),
            senderPhotoData = profile?.photoData,
            peerUid = peerUid,
            peerUsername = peerUsername
        )
    }

    private fun createEngineCallbacks(callId: String): WebRtcEngineCallbacks {
        return object : WebRtcEngineCallbacks {
            override fun onLocalIceCandidate(candidate: IceCandidatePayload) {
                val active = _callState.value
                if (active.callId != callId || !active.isActive) return
                scope.launch {
                    val payload = buildBasePayload(
                        callId = callId,
                        mediaType = active.mediaType,
                        peerUid = active.peerUid,
                        peerUsername = active.peerUsername
                    ).apply {
                        put("sdpMid", candidate.sdpMid)
                        put("sdpMLineIndex", candidate.sdpMLineIndex)
                        put("candidate", candidate.candidate)
                    }
                    signalSender.sendSignal(WsEventType.CALL_ICE_CANDIDATE, currentUserId, payload)
                }
            }

            override fun onPeerConnectionConnected() {
                val active = _callState.value
                if (active.callId != callId || !active.isActive) return
                ringTimeoutJob?.cancel()
                _callState.update { current ->
                    current.copy(
                        phase = CallPhase.CONNECTED,
                        connectedAtMs = if (current.connectedAtMs > 0L) current.connectedAtMs else System.currentTimeMillis(),
                        statusNote = ""
                    )
                }
            }

            override fun onPeerConnectionFailed(reason: String) {
                val active = _callState.value
                if (active.callId != callId || !active.isActive) return
                scope.launch {
                    sendTerminalSignal(WsEventType.CALL_END, active, "ice_failed")
                }
                finishCallLocally(reason = reason, logToHistory = active.connectedAtMs > 0L)
            }

            override fun onRemoteVideoTrackStateChanged(available: Boolean) {
                val active = _callState.value
                if (active.callId != callId || !active.isActive) return
                _callState.update {
                    it.copy(
                        isRemoteVideoEnabled = available,
                        mediaType = if (available) CallMediaType.VIDEO else it.mediaType
                    )
                }
            }
        }
    }

    private fun getOrCreateMediaEngine(): WebRtcMediaEngine {
        return mediaEngine ?: mediaEngineFactory().also { mediaEngine = it }
    }

    private fun scheduleTransientNoteClear() {
        statusClearJob?.cancel()
        statusClearJob = scope.launch {
            delay(2400L)
            _callState.update { current ->
                if (current.phase == CallPhase.CONNECTED) current.copy(statusNote = "") else current
            }
        }
    }

    companion object {
        private const val TAG = "WebRtcCoordinator"
        private const val OUTGOING_RING_TIMEOUT_MS = 45_000L
    }
}
