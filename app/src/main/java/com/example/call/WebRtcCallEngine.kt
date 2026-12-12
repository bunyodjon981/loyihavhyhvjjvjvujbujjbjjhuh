package com.example.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.example.model.CallType
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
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
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.util.concurrent.ConcurrentHashMap

class WebRtcCallEngine(private val context: Context) {
    companion object {
        private const val TAG = "WebRtcCallEngine"
        private var factoryInitialized = false
    }

    val eglBase: EglBase = EglBase.create()
    private val mainHandler = Handler(Looper.getMainLooper())

    private val audioManager: AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var localAudioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var videoCapturer: CameraVideoCapturer? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var localVideoSource: VideoSource? = null
    private var localVideoTrack: VideoTrack? = null

    private var audioFocusRequest: AudioFocusRequest? = null

    private data class PeerSession(
        val peerPhone: String,
        val peerConnection: PeerConnection,
        val pendingIceCandidates: MutableList<IceCandidate> = mutableListOf(),
        @Volatile var isRemoteDescriptionSet: Boolean = false,
        @Volatile var hasConnectedOnce: Boolean = false
    )

    private val peers = ConcurrentHashMap<String, PeerSession>()

    private val _localVideoTrackFlow = MutableStateFlow<VideoTrack?>(null)
    val localVideoTrackFlow: StateFlow<VideoTrack?> = _localVideoTrackFlow.asStateFlow()

    private val _remoteVideoTracks = MutableStateFlow<Map<String, VideoTrack>>(emptyMap())
    val remoteVideoTracks: StateFlow<Map<String, VideoTrack>> = _remoteVideoTracks.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<String>>(emptySet())
    val connectedPeers: StateFlow<Set<String>> = _connectedPeers.asStateFlow()

    private fun ensureFactory() {
        if (!factoryInitialized) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions()
            )
            factoryInitialized = true
        }
        if (peerConnectionFactory == null) {
            val encoderFactory = DefaultVideoEncoderFactory(
                eglBase.eglBaseContext,
                true,
                false
            )
            val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
            peerConnectionFactory = PeerConnectionFactory.builder()
                .setVideoEncoderFactory(encoderFactory)
                .setVideoDecoderFactory(decoderFactory)
                .createPeerConnectionFactory()
        }
    }

    fun startMediaSession(callType: CallType, speakerInitiallyOn: Boolean) {
        releaseSession()
        ensureFactory()
        configureAudioForCall(speakerInitiallyOn)

        val factory = peerConnectionFactory ?: return
        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
        }
        localAudioSource = factory.createAudioSource(audioConstraints)
        localAudioTrack = factory.createAudioTrack("aloqa_audio", localAudioSource)?.apply {
            setEnabled(true)
        }

        if (callType == CallType.VIDEO) {
            setupLocalVideo(factory)
        }
    }

    private fun setupLocalVideo(factory: PeerConnectionFactory) {
        try {
            val enumerator = Camera2Enumerator(context)
            val deviceName = enumerator.deviceNames.firstOrNull { enumerator.isFrontFacing(it) }
                ?: enumerator.deviceNames.firstOrNull()
                ?: return

            val capturer = enumerator.createCapturer(deviceName, null) ?: return
            videoCapturer = capturer
            surfaceTextureHelper =
                SurfaceTextureHelper.create("AloqaCaptureThread", eglBase.eglBaseContext)
            localVideoSource = factory.createVideoSource(capturer.isScreencast)
            capturer.initialize(surfaceTextureHelper, context, localVideoSource?.capturerObserver)
            capturer.startCapture(480, 360, 24)

            val track = factory.createVideoTrack("aloqa_video", localVideoSource)?.apply {
                setEnabled(true)
            }
            localVideoTrack = track
            _localVideoTrackFlow.value = track
        } catch (e: Exception) {
            Log.e(TAG, "Failed to initialize local camera", e)
        }
    }

    fun ensurePeerConnection(
        peerPhone: String,
        onIceCandidate: (IceCandidate) -> Unit,
        onPeerConnected: () -> Unit,
        onPeerDisconnected: () -> Unit
    ) {
        if (peers.containsKey(peerPhone)) return
        val factory = peerConnectionFactory ?: return

        val iceServers = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun1.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun2.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun3.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun4.l.google.com:19302").createIceServer()
        )

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val pc = factory.createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}

                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    val session = peers[peerPhone] ?: return
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            session.hasConnectedOnce = true
                            _connectedPeers.update { it + peerPhone }
                            mainHandler.post { onPeerConnected() }
                        }
                        PeerConnection.IceConnectionState.FAILED,
                        PeerConnection.IceConnectionState.CLOSED -> {
                            _connectedPeers.update { it - peerPhone }
                            if (session.hasConnectedOnce) {
                                mainHandler.post { onPeerDisconnected() }
                            }
                        }
                        else -> {}
                    }
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}

                override fun onIceCandidate(candidate: IceCandidate?) {
                    candidate?.let(onIceCandidate)
                }

                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}

                override fun onAddStream(stream: MediaStream?) {
                    val track = stream?.videoTracks?.firstOrNull()
                    if (track != null) {
                        publishRemoteVideoTrack(peerPhone, track)
                    }
                }

                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(channel: DataChannel?) {}
                override fun onRenegotiationNeeded() {}

                override fun onAddTrack(
                    receiver: RtpReceiver?,
                    mediaStreams: Array<out MediaStream>?
                ) {
                    val track = receiver?.track()
                    if (track is VideoTrack) {
                        publishRemoteVideoTrack(peerPhone, track)
                    }
                }

                override fun onTrack(transceiver: RtpTransceiver?) {
                    val track = transceiver?.receiver?.track()
                    if (track is VideoTrack) {
                        publishRemoteVideoTrack(peerPhone, track)
                    }
                }
            }
        ) ?: return

        val streamId = "aloqa_stream"
        localAudioTrack?.let { pc.addTrack(it, listOf(streamId)) }
        localVideoTrack?.let { pc.addTrack(it, listOf(streamId)) }

        peers[peerPhone] = PeerSession(peerPhone = peerPhone, peerConnection = pc)
    }

    private fun publishRemoteVideoTrack(peerPhone: String, track: VideoTrack) {
        mainHandler.post {
            try {
                track.setEnabled(true)
            } catch (_: Exception) {
            }
            _remoteVideoTracks.update { current ->
                current + (peerPhone to track)
            }
        }
    }

    fun createOfferForPeer(peerPhone: String, onOfferCreated: (SessionDescription) -> Unit) {
        val pc = peers[peerPhone]?.peerConnection ?: return
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
        }
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                if (sdp == null) return
                pc.setLocalDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        onOfferCreated(sdp)
                    }
                }, sdp)
            }
        }, constraints)
    }

    fun setRemoteOfferAndCreateAnswerForPeer(
        peerPhone: String,
        offerSdp: SessionDescription,
        onAnswerCreated: (SessionDescription) -> Unit
    ) {
        val session = peers[peerPhone] ?: return
        val pc = session.peerConnection
        pc.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                session.isRemoteDescriptionSet = true
                flushPendingCandidates(session)
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                }
                pc.createAnswer(object : SimpleSdpObserver() {
                    override fun onCreateSuccess(answerSdp: SessionDescription?) {
                        if (answerSdp == null) return
                        pc.setLocalDescription(object : SimpleSdpObserver() {
                            override fun onSetSuccess() {
                                onAnswerCreated(answerSdp)
                            }
                        }, answerSdp)
                    }
                }, constraints)
            }
        }, offerSdp)
    }

    fun setRemoteAnswerForPeer(peerPhone: String, answerSdp: SessionDescription) {
        val session = peers[peerPhone] ?: return
        session.peerConnection.setRemoteDescription(object : SimpleSdpObserver() {
            override fun onSetSuccess() {
                session.isRemoteDescriptionSet = true
                flushPendingCandidates(session)
            }
        }, answerSdp)
    }

    fun addRemoteIceCandidateForPeer(peerPhone: String, candidate: IceCandidate) {
        val session = peers[peerPhone] ?: return
        synchronized(session.pendingIceCandidates) {
            if (session.isRemoteDescriptionSet) {
                session.peerConnection.addIceCandidate(candidate)
            } else {
                session.pendingIceCandidates.add(candidate)
            }
        }
    }

    private fun flushPendingCandidates(session: PeerSession) {
        synchronized(session.pendingIceCandidates) {
            session.pendingIceCandidates.forEach { session.peerConnection.addIceCandidate(it) }
            session.pendingIceCandidates.clear()
        }
    }

    fun removePeer(peerPhone: String) {
        val session = peers.remove(peerPhone)
        _connectedPeers.update { it - peerPhone }
        _remoteVideoTracks.update { it - peerPhone }
        try {
            session?.peerConnection?.close()
            session?.peerConnection?.dispose()
        } catch (_: Exception) {
        }
    }

    fun setMuted(muted: Boolean) {
        localAudioTrack?.setEnabled(!muted)
        try {
            audioManager.isMicrophoneMute = muted
        } catch (_: Exception) {
        }
    }

    fun setCameraEnabled(enabled: Boolean) {
        localVideoTrack?.setEnabled(enabled)
    }

    fun switchCamera() {
        try {
            videoCapturer?.switchCamera(null)
        } catch (_: Exception) {
        }
    }

    fun setSpeakerphoneEnabled(enabled: Boolean) {
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (enabled) {
                    AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                } else {
                    AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
                val device = audioManager.availableCommunicationDevices.firstOrNull {
                    it.type == targetType
                }
                if (device != null) {
                    audioManager.setCommunicationDevice(device)
                } else if (!enabled) {
                    audioManager.clearCommunicationDevice()
                }
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = enabled
        } catch (e: Exception) {
            Log.w(TAG, "Speaker toggle failed: ${e.message}")
        }
    }

    private fun configureAudioForCall(speakerOn: Boolean) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .build()
                audioFocusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                @Suppress("DEPRECATION")
                audioManager.requestAudioFocus(
                    null,
                    AudioManager.STREAM_VOICE_CALL,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                )
            }
            setSpeakerphoneEnabled(speakerOn)
        } catch (_: Exception) {
        }
    }

    fun releaseSession() {
        _localVideoTrackFlow.value = null
        _remoteVideoTracks.value = emptyMap()
        _connectedPeers.value = emptySet()

        peers.values.forEach { session ->
            try {
                session.peerConnection.close()
                session.peerConnection.dispose()
            } catch (_: Exception) {
            }
        }
        peers.clear()

        try {
            videoCapturer?.stopCapture()
            videoCapturer?.dispose()
        } catch (_: Exception) {
        }
        videoCapturer = null

        try {
            surfaceTextureHelper?.dispose()
        } catch (_: Exception) {
        }
        surfaceTextureHelper = null

        try {
            localVideoTrack?.dispose()
            localVideoSource?.dispose()
            localAudioTrack?.dispose()
            localAudioSource?.dispose()
        } catch (_: Exception) {
        }
        localVideoTrack = null
        localVideoSource = null
        localAudioTrack = null
        localAudioSource = null

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            }
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
            audioManager.isMicrophoneMute = false
            audioManager.mode = AudioManager.MODE_NORMAL
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
            }
        } catch (_: Exception) {
        }
        audioFocusRequest = null
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {
            Log.w(TAG, "SDP create failure: $error")
        }

        override fun onSetFailure(error: String?) {
            Log.w(TAG, "SDP set failure: $error")
        }
    }
}
