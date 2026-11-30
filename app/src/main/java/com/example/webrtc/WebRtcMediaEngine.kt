package com.example.webrtc

import android.content.Context
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule

interface WebRtcEngineCallbacks {
    fun onLocalIceCandidate(candidate: IceCandidatePayload)
    fun onPeerConnectionConnected()
    fun onPeerConnectionFailed(reason: String)
    fun onRemoteVideoTrackStateChanged(available: Boolean)
}

interface WebRtcMediaEngine {
    val eglBaseContext: EglBase.Context?
    suspend fun prepareSession(isVideo: Boolean, callbacks: WebRtcEngineCallbacks): Result<Unit>
    suspend fun createOfferSdp(): Result<String>
    suspend fun applyRemoteOfferAndCreateAnswer(sdp: String, type: String): Result<String>
    suspend fun applyRemoteAnswer(sdp: String, type: String): Result<Unit>
    suspend fun addRemoteIceCandidate(ice: IceCandidatePayload)
    fun setMicMuted(muted: Boolean)
    fun setSpeakerphone(enabled: Boolean)
    suspend fun setLocalVideoEnabled(enabled: Boolean): Result<Boolean>
    fun switchCamera(onResult: (Boolean) -> Unit = {})
    fun attachLocalRenderer(renderer: SurfaceViewRenderer)
    fun detachLocalRenderer(renderer: SurfaceViewRenderer)
    fun attachRemoteRenderer(renderer: SurfaceViewRenderer)
    fun detachRemoteRenderer(renderer: SurfaceViewRenderer)
    fun closeSession()
}

class AndroidWebRtcMediaEngine(
    context: Context
) : WebRtcMediaEngine {

    private val appContext = context.applicationContext
    private val audioManager: AudioManager? =
        runCatching { appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager }.getOrNull()
    private val mutex = Mutex()

    private var factoryInitialized = false
    private var eglBase: EglBase? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var remoteVideoTrack: VideoTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var callbacks: WebRtcEngineCallbacks? = null

    private var localRenderer: SurfaceViewRenderer? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private var isFrontCamera: Boolean = true
    private var remoteDescriptionSet: Boolean = false
    private val pendingRemoteCandidates = mutableListOf<IceCandidate>()

    private var savedAudioMode: Int? = null
    private var savedSpeakerphone: Boolean? = null

    override val eglBaseContext: EglBase.Context?
        get() = ensureEglBase()?.eglBaseContext

    private fun ensureEglBase(): EglBase? {
        if (eglBase == null) {
            eglBase = runCatching { EglBase.create() }.getOrNull()
        }
        return eglBase
    }

    private fun ensureFactory(): PeerConnectionFactory {
        if (!factoryInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            factoryInitialized = true
        }
        peerConnectionFactory?.let { return it }

        val egl = ensureEglBase() ?: throw IllegalStateException("EGL context unavailable.")
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .createAudioDeviceModule()
        val encoderFactory = DefaultVideoEncoderFactory(egl.eglBaseContext, true, true)
        val decoderFactory = DefaultVideoDecoderFactory(egl.eglBaseContext)
        val factory = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .setVideoEncoderFactory(encoderFactory)
            .setVideoDecoderFactory(decoderFactory)
            .createPeerConnectionFactory()
        adm.release()
        peerConnectionFactory = factory
        return factory
    }

    override suspend fun prepareSession(
        isVideo: Boolean,
        callbacks: WebRtcEngineCallbacks
    ): Result<Unit> = mutex.withLock {
        runCatching {
            closeSessionLocked()
            this.callbacks = callbacks
            remoteDescriptionSet = false
            pendingRemoteCandidates.clear()
            configureAudioForCall(speakerOn = isVideo)

            val factory = ensureFactory()
            val rtcConfig = PeerConnection.RTCConfiguration(DEFAULT_ICE_SERVERS).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                iceTransportsType = PeerConnection.IceTransportsType.ALL
            }

            val pc = factory.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) = Unit

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            this@AndroidWebRtcMediaEngine.callbacks?.onPeerConnectionConnected()
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            this@AndroidWebRtcMediaEngine.callbacks?.onPeerConnectionFailed("ICE connection failed")
                        }
                        else -> Unit
                    }
                }

                override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                    when (newState) {
                        PeerConnection.PeerConnectionState.CONNECTED -> {
                            this@AndroidWebRtcMediaEngine.callbacks?.onPeerConnectionConnected()
                        }
                        PeerConnection.PeerConnectionState.FAILED -> {
                            this@AndroidWebRtcMediaEngine.callbacks?.onPeerConnectionFailed("Peer connection lost")
                        }
                        else -> Unit
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) = Unit

                override fun onIceCandidate(candidate: IceCandidate?) {
                    candidate ?: return
                    this@AndroidWebRtcMediaEngine.callbacks?.onLocalIceCandidate(
                        IceCandidatePayload(
                            sdpMid = candidate.sdpMid.orEmpty(),
                            sdpMLineIndex = candidate.sdpMLineIndex,
                            candidate = candidate.sdp
                        )
                    )
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit

                override fun onAddStream(stream: MediaStream?) {
                    val track = stream?.videoTracks?.firstOrNull() ?: return
                    attachRemoteTrack(track)
                }

                override fun onRemoveStream(stream: MediaStream?) {
                    remoteVideoTrack = null
                    this@AndroidWebRtcMediaEngine.callbacks?.onRemoteVideoTrackStateChanged(false)
                }

                override fun onDataChannel(channel: DataChannel?) = Unit
                override fun onRenegotiationNeeded() = Unit

                override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                    val track = receiver?.track() as? VideoTrack ?: return
                    attachRemoteTrack(track)
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track() as? VideoTrack ?: return
                    attachRemoteTrack(track)
                }
            }) ?: throw IllegalStateException("Unable to create WebRTC PeerConnection.")

            peerConnection = pc

            val audioConstraints = MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            }
            val srcAudio = factory.createAudioSource(audioConstraints)
            audioSource = srcAudio
            val trackAudio = factory.createAudioTrack(LOCAL_AUDIO_TRACK_ID, srcAudio).apply {
                setEnabled(true)
            }
            localAudioTrack = trackAudio
            pc.addTrack(trackAudio, listOf(LOCAL_STREAM_ID))

            if (isVideo) {
                enableLocalVideoLocked(factory, pc)
            }
        }.onFailure { err ->
            Log.e(TAG, "Failed to prepare WebRTC session", err)
            closeSessionLocked()
        }
    }

    private fun attachRemoteTrack(track: VideoTrack) {
        remoteVideoTrack = track
        track.setEnabled(true)
        remoteRenderer?.let { sink ->
            runCatching { track.addSink(sink) }
        }
        callbacks?.onRemoteVideoTrackStateChanged(true)
    }

    private fun enableLocalVideoLocked(factory: PeerConnectionFactory, pc: PeerConnection): Boolean {
        if (localVideoTrack != null) {
            localVideoTrack?.setEnabled(true)
            runCatching { videoCapturer?.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS) }
            return true
        }
        val egl = ensureEglBase() ?: return false
        val capturer = createCameraCapturer() ?: return false
        val textureHelper = SurfaceTextureHelper.create("NeonWebRtcCapture", egl.eglBaseContext)
        val srcVideo = factory.createVideoSource(capturer.isScreencast)
        capturer.initialize(textureHelper, appContext, srcVideo.capturerObserver)
        runCatching { capturer.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS) }
            .onFailure {
                runCatching { capturer.dispose() }
                runCatching { textureHelper.dispose() }
                runCatching { srcVideo.dispose() }
                throw it
            }

        val trackVideo = factory.createVideoTrack(LOCAL_VIDEO_TRACK_ID, srcVideo).apply {
            setEnabled(true)
        }
        videoCapturer = capturer
        surfaceTextureHelper = textureHelper
        videoSource = srcVideo
        localVideoTrack = trackVideo
        localRenderer?.let { sink ->
            runCatching { trackVideo.addSink(sink) }
        }
        pc.addTrack(trackVideo, listOf(LOCAL_STREAM_ID))
        return true
    }

    private fun createCameraCapturer(): CameraVideoCapturer? {
        val enumerator: CameraEnumerator = Camera2Enumerator(appContext)
        val deviceNames = enumerator.deviceNames
        val frontName = deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
        val backName = deviceNames.firstOrNull { enumerator.isBackFacing(it) }
        val chosen = if (isFrontCamera) frontName ?: backName else backName ?: frontName
        if (chosen != null) {
            isFrontCamera = enumerator.isFrontFacing(chosen)
            return enumerator.createCapturer(chosen, null)
        }
        return null
    }

    override suspend fun createOfferSdp(): Result<String> = mutex.withLock {
        val pc = peerConnection ?: return Result.failure(IllegalStateException("No active PeerConnection."))
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }
        val offerDesc = createSdpAsync { observer -> pc.createOffer(observer, constraints) }
            .getOrElse { return Result.failure(it) }
        setLocalDescriptionAsync(pc, offerDesc)
            .getOrElse { return Result.failure(it) }
        return Result.success(offerDesc.description)
    }

    override suspend fun applyRemoteOfferAndCreateAnswer(
        sdp: String,
        type: String
    ): Result<String> = mutex.withLock {
        val pc = peerConnection ?: return Result.failure(IllegalStateException("No active PeerConnection."))
        val sdpType = SessionDescription.Type.fromCanonicalForm(type.lowercase().ifBlank { "offer" })
        val remoteDesc = SessionDescription(sdpType, sdp)
        setRemoteDescriptionAsync(pc, remoteDesc)
            .getOrElse { return Result.failure(it) }
        remoteDescriptionSet = true
        drainPendingCandidatesLocked(pc)

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }
        val answerDesc = createSdpAsync { observer -> pc.createAnswer(observer, constraints) }
            .getOrElse { return Result.failure(it) }
        setLocalDescriptionAsync(pc, answerDesc)
            .getOrElse { return Result.failure(it) }
        return Result.success(answerDesc.description)
    }

    override suspend fun applyRemoteAnswer(sdp: String, type: String): Result<Unit> = mutex.withLock {
        val pc = peerConnection ?: return Result.failure(IllegalStateException("No active PeerConnection."))
        val sdpType = SessionDescription.Type.fromCanonicalForm(type.lowercase().ifBlank { "answer" })
        val remoteDesc = SessionDescription(sdpType, sdp)
        setRemoteDescriptionAsync(pc, remoteDesc)
            .getOrElse { return Result.failure(it) }
        remoteDescriptionSet = true
        drainPendingCandidatesLocked(pc)
        return Result.success(Unit)
    }

    override suspend fun addRemoteIceCandidate(ice: IceCandidatePayload) {
        mutex.withLock {
            val candidate = IceCandidate(ice.sdpMid, ice.sdpMLineIndex, ice.candidate)
            val pc = peerConnection
            if (pc != null && remoteDescriptionSet) {
                runCatching { pc.addIceCandidate(candidate) }
            } else {
                pendingRemoteCandidates.add(candidate)
            }
        }
    }

    private fun drainPendingCandidatesLocked(pc: PeerConnection) {
        if (pendingRemoteCandidates.isEmpty()) return
        val toAdd = pendingRemoteCandidates.toList()
        pendingRemoteCandidates.clear()
        toAdd.forEach { cand ->
            runCatching { pc.addIceCandidate(cand) }
        }
    }

    override fun setMicMuted(muted: Boolean) {
        runCatching {
            localAudioTrack?.setEnabled(!muted)
            audioManager?.isMicrophoneMute = muted
        }
    }

    override fun setSpeakerphone(enabled: Boolean) {
        runCatching {
            audioManager?.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager?.isSpeakerphoneOn = enabled
        }
    }

    override suspend fun setLocalVideoEnabled(enabled: Boolean): Result<Boolean> = mutex.withLock {
        runCatching {
            val pc = peerConnection ?: return@runCatching false
            val factory = peerConnectionFactory ?: return@runCatching false
            if (enabled) {
                val track = localVideoTrack
                if (track == null) {
                    val created = enableLocalVideoLocked(factory, pc)
                    created
                } else {
                    track.setEnabled(true)
                    runCatching { videoCapturer?.startCapture(VIDEO_WIDTH, VIDEO_HEIGHT, VIDEO_FPS) }
                    false
                }
            } else {
                localVideoTrack?.setEnabled(false)
                runCatching { videoCapturer?.stopCapture() }
                false
            }
        }
    }

    override fun switchCamera(onResult: (Boolean) -> Unit) {
        val capturer = videoCapturer
        if (capturer == null) {
            onResult(isFrontCamera)
            return
        }
        capturer.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
            override fun onCameraSwitchDone(isFront: Boolean) {
                isFrontCamera = isFront
                localRenderer?.setMirror(isFront)
                onResult(isFront)
            }

            override fun onCameraSwitchError(errorDescription: String?) {
                Log.w(TAG, "Camera switch error: $errorDescription")
                onResult(isFrontCamera)
            }
        })
    }

    override fun attachLocalRenderer(renderer: SurfaceViewRenderer) {
        val ctx = ensureEglBase()?.eglBaseContext ?: return
        if (localRenderer !== renderer) {
            runCatching {
                renderer.init(ctx, null)
                renderer.setMirror(isFrontCamera)
                renderer.setEnableHardwareScaler(true)
                renderer.setZOrderMediaOverlay(true)
            }
        }
        localRenderer = renderer
        localVideoTrack?.let { track ->
            runCatching { track.addSink(renderer) }
        }
    }

    override fun detachLocalRenderer(renderer: SurfaceViewRenderer) {
        runCatching { localVideoTrack?.removeSink(renderer) }
        if (localRenderer === renderer) {
            localRenderer = null
        }
        runCatching { renderer.release() }
    }

    override fun attachRemoteRenderer(renderer: SurfaceViewRenderer) {
        val ctx = ensureEglBase()?.eglBaseContext ?: return
        if (remoteRenderer !== renderer) {
            runCatching {
                renderer.init(ctx, null)
                renderer.setMirror(false)
                renderer.setEnableHardwareScaler(true)
            }
        }
        remoteRenderer = renderer
        remoteVideoTrack?.let { track ->
            runCatching { track.addSink(renderer) }
        }
    }

    override fun detachRemoteRenderer(renderer: SurfaceViewRenderer) {
        runCatching { remoteVideoTrack?.removeSink(renderer) }
        if (remoteRenderer === renderer) {
            remoteRenderer = null
        }
        runCatching { renderer.release() }
    }

    override fun closeSession() {
        closeSessionLocked()
    }

    private fun closeSessionLocked() {
        callbacks = null
        remoteDescriptionSet = false
        pendingRemoteCandidates.clear()

        runCatching { localVideoTrack?.let { track -> localRenderer?.let { track.removeSink(it) } } }
        runCatching { remoteVideoTrack?.let { track -> remoteRenderer?.let { track.removeSink(it) } } }
        localRenderer = null
        remoteRenderer = null
        remoteVideoTrack = null

        runCatching { videoCapturer?.stopCapture() }
        runCatching { videoCapturer?.dispose() }
        videoCapturer = null

        runCatching { surfaceTextureHelper?.dispose() }
        surfaceTextureHelper = null

        runCatching { localVideoTrack?.dispose() }
        localVideoTrack = null
        runCatching { videoSource?.dispose() }
        videoSource = null

        runCatching { localAudioTrack?.dispose() }
        localAudioTrack = null
        runCatching { audioSource?.dispose() }
        audioSource = null

        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        peerConnection = null

        restoreAudioSettings()
    }

    private fun configureAudioForCall(speakerOn: Boolean) {
        val am = audioManager ?: return
        runCatching {
            if (savedAudioMode == null) {
                savedAudioMode = am.mode
            }
            if (savedSpeakerphone == null) {
                savedSpeakerphone = am.isSpeakerphoneOn
            }
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isMicrophoneMute = false
            am.isSpeakerphoneOn = speakerOn
        }
    }

    private fun restoreAudioSettings() {
        val am = audioManager ?: return
        runCatching {
            am.isMicrophoneMute = false
            savedSpeakerphone?.let { am.isSpeakerphoneOn = it }
            savedAudioMode?.let { am.mode = it }
        }
        savedAudioMode = null
        savedSpeakerphone = null
    }

    private suspend fun createSdpAsync(
        block: (SdpObserver) -> Unit
    ): Result<SessionDescription> {
        val deferred = CompletableDeferred<Result<SessionDescription>>()
        block(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp != null) {
                    deferred.complete(Result.success(sdp))
                } else {
                    deferred.complete(Result.failure(IllegalStateException("Empty SDP generated.")))
                }
            }

            override fun onCreateFailure(error: String?) {
                deferred.complete(Result.failure(IllegalStateException(error ?: "SDP creation failed.")))
            }

            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String?) = Unit
        })
        return deferred.await()
    }

    private suspend fun setLocalDescriptionAsync(
        pc: PeerConnection,
        sdp: SessionDescription
    ): Result<Unit> {
        val deferred = CompletableDeferred<Result<Unit>>()
        pc.setLocalDescription(object : SdpObserver {
            override fun onSetSuccess() {
                deferred.complete(Result.success(Unit))
            }

            override fun onSetFailure(error: String?) {
                deferred.complete(Result.failure(IllegalStateException(error ?: "setLocalDescription failed.")))
            }

            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onCreateFailure(error: String?) = Unit
        }, sdp)
        return deferred.await()
    }

    private suspend fun setRemoteDescriptionAsync(
        pc: PeerConnection,
        sdp: SessionDescription
    ): Result<Unit> {
        val deferred = CompletableDeferred<Result<Unit>>()
        pc.setRemoteDescription(object : SdpObserver {
            override fun onSetSuccess() {
                deferred.complete(Result.success(Unit))
            }

            override fun onSetFailure(error: String?) {
                deferred.complete(Result.failure(IllegalStateException(error ?: "setRemoteDescription failed.")))
            }

            override fun onCreateSuccess(sdp: SessionDescription?) = Unit
            override fun onCreateFailure(error: String?) = Unit
        }, sdp)
        return deferred.await()
    }

    companion object {
        private const val TAG = "NeonWebRtc"
        private const val LOCAL_STREAM_ID = "neon_call_stream"
        private const val LOCAL_AUDIO_TRACK_ID = "neon_audio_0"
        private const val LOCAL_VIDEO_TRACK_ID = "neon_video_0"
        private const val VIDEO_WIDTH = 1280
        private const val VIDEO_HEIGHT = 720
        private const val VIDEO_FPS = 30

        private val DEFAULT_ICE_SERVERS = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer()
        )
    }
}
