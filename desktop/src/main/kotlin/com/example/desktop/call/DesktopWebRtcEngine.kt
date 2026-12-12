package com.example.desktop.call

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.example.desktop.model.CallType
import dev.onvoid.webrtc.CreateSessionDescriptionObserver
import dev.onvoid.webrtc.PeerConnectionFactory
import dev.onvoid.webrtc.PeerConnectionObserver
import dev.onvoid.webrtc.RTCConfiguration
import dev.onvoid.webrtc.RTCIceCandidate
import dev.onvoid.webrtc.RTCIceConnectionState
import dev.onvoid.webrtc.RTCIceServer
import dev.onvoid.webrtc.RTCOfferOptions
import dev.onvoid.webrtc.RTCAnswerOptions
import dev.onvoid.webrtc.RTCPeerConnection
import dev.onvoid.webrtc.RTCRtpTransceiver
import dev.onvoid.webrtc.RTCSdpType
import dev.onvoid.webrtc.RTCSessionDescription
import dev.onvoid.webrtc.SetSessionDescriptionObserver
import dev.onvoid.webrtc.media.MediaDevices
import dev.onvoid.webrtc.media.MediaStreamTrack
import dev.onvoid.webrtc.media.FourCC
import dev.onvoid.webrtc.media.audio.AudioDeviceModule
import dev.onvoid.webrtc.media.audio.AudioOptions
import dev.onvoid.webrtc.media.audio.AudioTrack
import dev.onvoid.webrtc.media.audio.AudioTrackSource
import dev.onvoid.webrtc.media.video.VideoBufferConverter
import dev.onvoid.webrtc.media.video.VideoDevice
import dev.onvoid.webrtc.media.video.VideoDeviceSource
import dev.onvoid.webrtc.media.video.VideoFrame
import dev.onvoid.webrtc.media.video.VideoTrack
import dev.onvoid.webrtc.media.video.VideoTrackSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import java.util.concurrent.ConcurrentHashMap

class DesktopWebRtcEngine {
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var audioModule: AudioDeviceModule? = null
    private var peerConnectionFactory: PeerConnectionFactory? = null
    private var localAudioSource: AudioTrackSource? = null
    private var localAudioTrack: AudioTrack? = null

    private var videoDevices: List<VideoDevice> = emptyList()
    private var currentCameraIndex: Int = 0
    private var videoSource: VideoDeviceSource? = null
    private var localVideoTrack: VideoTrack? = null
    private var localVideoSink: VideoTrackSink? = null

    private data class PeerSession(
        val peerPhone: String,
        val peerConnection: RTCPeerConnection,
        val pendingIceCandidates: MutableList<RTCIceCandidate> = mutableListOf(),
        @Volatile var isRemoteDescriptionSet: Boolean = false,
        @Volatile var hasConnectedOnce: Boolean = false,
        var remoteVideoTrack: VideoTrack? = null,
        var remoteVideoSink: VideoTrackSink? = null
    )

    private val peers = ConcurrentHashMap<String, PeerSession>()

    private val _localVideoFrame = MutableStateFlow<ImageBitmap?>(null)
    val localVideoFrame: StateFlow<ImageBitmap?> = _localVideoFrame.asStateFlow()

    private val _remoteVideoFrames = MutableStateFlow<Map<String, ImageBitmap>>(emptyMap())
    val remoteVideoFrames: StateFlow<Map<String, ImageBitmap>> = _remoteVideoFrames.asStateFlow()

    private val _connectedPeers = MutableStateFlow<Set<String>>(emptySet())
    val connectedPeers: StateFlow<Set<String>> = _connectedPeers.asStateFlow()

    private fun ensureFactory() {
        if (peerConnectionFactory != null) return
        val adm = AudioDeviceModule()
        runCatching {
            val captures = MediaDevices.getAudioCaptureDevices()
            val renders = MediaDevices.getAudioRenderDevices()
            if (captures.isNotEmpty()) adm.setRecordingDevice(captures.first())
            if (renders.isNotEmpty()) adm.setPlayoutDevice(renders.first())
            adm.initRecording()
            adm.initPlayout()
        }
        audioModule = adm
        peerConnectionFactory = PeerConnectionFactory(adm)
    }

    fun startMediaSession(callType: CallType, speakerInitiallyOn: Boolean) {
        releaseSession()
        ensureFactory()
        setSpeakerphoneEnabled(speakerInitiallyOn)

        val factory = peerConnectionFactory ?: return
        val audioOptions = AudioOptions().apply {
            echoCancellation = true
            noiseSuppression = true
            autoGainControl = true
        }
        runCatching {
            localAudioSource = factory.createAudioSource(audioOptions)
            localAudioTrack = factory.createAudioTrack("aloqa_audio", localAudioSource)?.apply {
                setEnabled(true)
            }
        }

        if (callType == CallType.VIDEO) {
            setupLocalVideo(factory)
        }
    }

    private fun setupLocalVideo(factory: PeerConnectionFactory) {
        runCatching {
            videoDevices = MediaDevices.getVideoCaptureDevices()
            if (videoDevices.isEmpty()) return
            currentCameraIndex = currentCameraIndex.coerceIn(0, videoDevices.lastIndex)
            val device = videoDevices[currentCameraIndex]

            val source = VideoDeviceSource().apply {
                setVideoCaptureDevice(device)
                val caps = runCatching { MediaDevices.getVideoCaptureCapabilities(device) }.getOrNull()
                val preferred = caps?.firstOrNull { it.width in 480..720 } ?: caps?.firstOrNull()
                if (preferred != null) {
                    setVideoCaptureCapability(preferred)
                }
            }
            val track = factory.createVideoTrack("aloqa_video", source).apply {
                setEnabled(true)
            }
            val sink = VideoTrackSink { frame ->
                val bmp = frameToImageBitmap(frame)
                frame.release()
                if (bmp != null) {
                    _localVideoFrame.value = bmp
                }
            }
            track.addSink(sink)
            source.start()

            videoSource = source
            localVideoTrack = track
            localVideoSink = sink
        }
    }

    fun ensurePeerConnection(
        peerPhone: String,
        onIceCandidate: (RTCIceCandidate) -> Unit,
        onPeerConnected: () -> Unit,
        onPeerDisconnected: () -> Unit
    ) {
        if (peers.containsKey(peerPhone)) return
        val factory = peerConnectionFactory ?: return

        val config = RTCConfiguration().apply {
            listOf(
                "stun:stun.l.google.com:19302",
                "stun:stun1.l.google.com:19302",
                "stun:stun2.l.google.com:19302",
                "stun:stun3.l.google.com:19302",
                "stun:stun4.l.google.com:19302"
            ).forEach { url ->
                iceServers.add(RTCIceServer().apply { urls.add(url) })
            }
        }

        val observer = object : PeerConnectionObserver {
            override fun onIceCandidate(candidate: RTCIceCandidate) {
                onIceCandidate(candidate)
            }

            override fun onIceConnectionChange(state: RTCIceConnectionState) {
                val session = peers[peerPhone] ?: return
                when (state) {
                    RTCIceConnectionState.CONNECTED,
                    RTCIceConnectionState.COMPLETED -> {
                        session.hasConnectedOnce = true
                        _connectedPeers.update { it + peerPhone }
                        mainScope.launch { onPeerConnected() }
                    }
                    RTCIceConnectionState.FAILED,
                    RTCIceConnectionState.CLOSED -> {
                        _connectedPeers.update { it - peerPhone }
                        if (session.hasConnectedOnce) {
                            mainScope.launch { onPeerDisconnected() }
                        }
                    }
                    else -> {}
                }
            }

            override fun onTrack(transceiver: RTCRtpTransceiver) {
                val track = transceiver.receiver?.track ?: return
                if (track.kind == MediaStreamTrack.VIDEO_TRACK_KIND && track is VideoTrack) {
                    attachRemoteVideoTrack(peerPhone, track)
                }
            }
        }

        val pc = factory.createPeerConnection(config, observer) ?: return
        val streamIds = listOf("aloqa_stream")
        localAudioTrack?.let { pc.addTrack(it, streamIds) }
        localVideoTrack?.let { pc.addTrack(it, streamIds) }

        peers[peerPhone] = PeerSession(peerPhone = peerPhone, peerConnection = pc)
    }

    private fun attachRemoteVideoTrack(peerPhone: String, track: VideoTrack) {
        val session = peers[peerPhone] ?: return
        runCatching {
            track.setEnabled(true)
            session.remoteVideoSink?.let { oldSink ->
                session.remoteVideoTrack?.removeSink(oldSink)
            }
            val sink = VideoTrackSink { frame ->
                val bmp = frameToImageBitmap(frame)
                frame.release()
                if (bmp != null) {
                    _remoteVideoFrames.update { it + (peerPhone to bmp) }
                }
            }
            track.addSink(sink)
            session.remoteVideoTrack = track
            session.remoteVideoSink = sink
        }
    }

    fun createOfferForPeer(peerPhone: String, onOfferCreated: (RTCSessionDescription) -> Unit) {
        val pc = peers[peerPhone]?.peerConnection ?: return
        pc.createOffer(
            RTCOfferOptions(),
            object : CreateSessionDescriptionObserver {
                override fun onSuccess(description: RTCSessionDescription) {
                    pc.setLocalDescription(
                        description,
                        object : SetSessionDescriptionObserver {
                            override fun onSuccess() {
                                onOfferCreated(description)
                            }
                            override fun onFailure(error: String) {}
                        }
                    )
                }

                override fun onFailure(error: String) {}
            }
        )
    }

    fun setRemoteOfferAndCreateAnswerForPeer(
        peerPhone: String,
        sdpType: String,
        sdpText: String,
        onAnswerCreated: (RTCSessionDescription) -> Unit
    ) {
        val session = peers[peerPhone] ?: return
        val pc = session.peerConnection
        val offer = RTCSessionDescription(parseSdpType(sdpType, RTCSdpType.OFFER), sdpText)
        pc.setRemoteDescription(
            offer,
            object : SetSessionDescriptionObserver {
                override fun onSuccess() {
                    session.isRemoteDescriptionSet = true
                    flushPendingCandidates(session)
                    pc.createAnswer(
                        RTCAnswerOptions(),
                        object : CreateSessionDescriptionObserver {
                            override fun onSuccess(description: RTCSessionDescription) {
                                pc.setLocalDescription(
                                    description,
                                    object : SetSessionDescriptionObserver {
                                        override fun onSuccess() {
                                            onAnswerCreated(description)
                                        }
                                        override fun onFailure(error: String) {}
                                    }
                                )
                            }

                            override fun onFailure(error: String) {}
                        }
                    )
                }

                override fun onFailure(error: String) {}
            }
        )
    }

    fun setRemoteAnswerForPeer(peerPhone: String, sdpType: String, sdpText: String) {
        val session = peers[peerPhone] ?: return
        val answer = RTCSessionDescription(parseSdpType(sdpType, RTCSdpType.ANSWER), sdpText)
        session.peerConnection.setRemoteDescription(
            answer,
            object : SetSessionDescriptionObserver {
                override fun onSuccess() {
                    session.isRemoteDescriptionSet = true
                    flushPendingCandidates(session)
                }

                override fun onFailure(error: String) {}
            }
        )
    }

    fun addRemoteIceCandidateForPeer(
        peerPhone: String,
        sdpMid: String,
        sdpMLineIndex: Int,
        candidateStr: String
    ) {
        val session = peers[peerPhone] ?: return
        val candidate = RTCIceCandidate(sdpMid, sdpMLineIndex, candidateStr)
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
        _remoteVideoFrames.update { it - peerPhone }
        runCatching {
            session?.remoteVideoSink?.let { sink ->
                session.remoteVideoTrack?.removeSink(sink)
            }
            session?.peerConnection?.close()
        }
    }

    fun setMuted(muted: Boolean) {
        runCatching { localAudioTrack?.setEnabled(!muted) }
        runCatching { audioModule?.setMicrophoneMute(muted) }
    }

    fun setCameraEnabled(enabled: Boolean) {
        runCatching { localVideoTrack?.setEnabled(enabled) }
    }

    fun switchCamera() {
        val factory = peerConnectionFactory ?: return
        if (videoDevices.size <= 1) return
        currentCameraIndex = (currentCameraIndex + 1) % videoDevices.size
        runCatching {
            localVideoSink?.let { localVideoTrack?.removeSink(it) }
            videoSource?.stop()
            videoSource?.dispose()
            localVideoTrack?.dispose()
        }
        setupLocalVideo(factory)
        val newTrack = localVideoTrack ?: return
        peers.values.forEach { session ->
            runCatching {
                session.peerConnection.senders.firstOrNull {
                    it.track?.kind == MediaStreamTrack.VIDEO_TRACK_KIND
                }?.replaceTrack(newTrack)
            }
        }
    }

    fun setSpeakerphoneEnabled(enabled: Boolean) {
        runCatching {
            val adm = audioModule ?: return@runCatching
            adm.setSpeakerMute(false)
            val maxVol = adm.maxSpeakerVolume.coerceAtLeast(100)
            adm.setSpeakerVolume(if (enabled) maxVol else (maxVol * 0.6f).toInt())
        }
    }

    fun releaseSession() {
        _localVideoFrame.value = null
        _remoteVideoFrames.value = emptyMap()
        _connectedPeers.value = emptySet()

        peers.values.forEach { session ->
            runCatching {
                session.remoteVideoSink?.let { sink ->
                    session.remoteVideoTrack?.removeSink(sink)
                }
                session.peerConnection.close()
            }
        }
        peers.clear()

        runCatching {
            localVideoSink?.let { localVideoTrack?.removeSink(it) }
            videoSource?.stop()
            videoSource?.dispose()
            localVideoTrack?.dispose()
            localAudioTrack?.dispose()
            localAudioSource?.dispose()
        }
        localVideoSink = null
        videoSource = null
        localVideoTrack = null
        localAudioTrack = null
        localAudioSource = null
    }

    private fun parseSdpType(raw: String, fallback: RTCSdpType): RTCSdpType {
        return when (raw.lowercase()) {
            "offer" -> RTCSdpType.OFFER
            "answer" -> RTCSdpType.ANSWER
            "pranswer" -> RTCSdpType.PR_ANSWER
            "rollback" -> RTCSdpType.ROLLBACK
            else -> fallback
        }
    }

    private fun frameToImageBitmap(frame: VideoFrame): ImageBitmap? {
        return try {
            val i420 = frame.buffer.toI420()
            val width = i420.width
            val height = i420.height
            if (width <= 0 || height <= 0) {
                i420.release()
                return null
            }
            val bgra = ByteArray(width * height * 4)
            VideoBufferConverter.convertFromI420(i420, bgra, FourCC.BGRA)
            i420.release()
            val info = ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.PREMUL)
            Image.makeRaster(info, bgra, width * 4).toComposeImageBitmap()
        } catch (_: Exception) {
            null
        }
    }
}
