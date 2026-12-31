package app.homeremote.ring

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Hands pictures to whichever view is on screen; that can change during a call, when the phone is turned. */
class VideoFeed : VideoSink {
    val egl: EglBase by lazy { EglBase.create() }
    @Volatile var view: VideoSink? = null
    @Volatile var onFrame: () -> Unit = {}
    override fun onFrame(frame: VideoFrame) {
        view?.onFrame(frame)
        onFrame()
    }
}

class WebRtcPeer(context: Context, feed: VideoFeed) : Peer {
    override var onCandidate: (String, Int) -> Unit = { _, _ -> }
    override var onVideo: () -> Unit = {}
    override var onLost: () -> Unit = {}

    private val route = AudioRoute(context)
    private val sound: JavaAudioDeviceModule
    private val factory: PeerConnectionFactory
    private val connection: PeerConnection
    private val microphone: RtpTransceiver
    private var source: AudioSource? = null
    private var voice: AudioTrack? = null

    init {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions())
        sound = JavaAudioDeviceModule.builder(context.applicationContext).createAudioDeviceModule()
        factory = PeerConnectionFactory.builder().setAudioDeviceModule(sound)
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(feed.egl.eglBaseContext)).createPeerConnectionFactory()
        val servers = STUN.map { PeerConnection.IceServer.builder(it).createIceServer() }
        val config = PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
        connection = factory.createPeerConnection(config, Watcher()) ?: throw IOException("This phone couldn't start a video call")
        // Room for a voice is agreed on at the start, but the microphone isn't opened until there is a track.
        microphone = connection.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV),
        )
        val video = connection.addTransceiver(
            MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY),
        )
        feed.onFrame = { onVideo() }
        (video.receiver.track() as VideoTrack).addSink(feed)
        route.open()
    }

    override suspend fun offer(): String {
        val offer = suspendCancellableCoroutine { done ->
            connection.createOffer(object : Sdp() {
                override fun onCreateSuccess(description: SessionDescription) = done.resume(description)
                override fun onCreateFailure(error: String?) = done.resumeWithException(IOException("Video call: $error"))
            }, MediaConstraints())
        }
        set { connection.setLocalDescription(it, offer) }
        return offer.description
    }

    override suspend fun answer(sdp: String) = set { connection.setRemoteDescription(it, SessionDescription(SessionDescription.Type.ANSWER, sdp)) }

    private suspend fun set(start: (SdpObserver) -> Unit) = suspendCancellableCoroutine { done ->
        start(object : Sdp() {
            override fun onSetSuccess() = done.resume(Unit)
            override fun onSetFailure(error: String?) = done.resumeWithException(IOException("Video call: $error"))
        })
    }

    override fun candidate(candidate: String, line: Int) {
        connection.addIceCandidate(IceCandidate("", line, candidate))
    }

    override fun talk(on: Boolean) {
        if (on && voice == null) {
            source = factory.createAudioSource(MediaConstraints())
            voice = factory.createAudioTrack("voice", source)
        }
        microphone.sender.setTrack(if (on) voice else null, false)
    }

    override fun close() {
        connection.dispose()
        voice?.dispose()
        source?.dispose()
        factory.dispose()
        sound.release()
        route.close()
    }

    private open class Sdp : SdpObserver {
        override fun onCreateSuccess(description: SessionDescription) = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetSuccess() = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private inner class Watcher : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) = onCandidate(candidate.sdp, candidate.sdpMLineIndex)
        override fun onConnectionChange(state: PeerConnection.PeerConnectionState) {
            if (state == PeerConnection.PeerConnectionState.FAILED) onLost()
        }
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
    }

    private companion object {
        val STUN = listOf("stun:stun.kinesisvideo.us-east-1.amazonaws.com:443", "stun:stun.kinesisvideo.us-west-2.amazonaws.com:443", "stun:stun.l.google.com:19302")
    }
}

/** Call audio, for its echo cancelling, but out loud: a call would otherwise use the earpiece. */
private class AudioRoute(context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private var before = AudioManager.MODE_NORMAL

    fun open() {
        before = audio.mode
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= 31) {
            val devices = audio.availableCommunicationDevices
            val chosen = devices.firstOrNull { it.type !in listOf(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_TELEPHONY) }
                ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            chosen?.let(audio::setCommunicationDevice)
        } else {
            @Suppress("DEPRECATION")
            audio.isSpeakerphoneOn = true
        }
    }

    fun close() {
        if (Build.VERSION.SDK_INT >= 31) audio.clearCommunicationDevice()
        else @Suppress("DEPRECATION") { audio.isSpeakerphoneOn = false }
        audio.mode = before
    }
}
