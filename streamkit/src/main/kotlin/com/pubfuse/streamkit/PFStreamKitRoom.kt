package com.pubfuse.streamkit

import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import livekit.org.webrtc.AudioTrack
import livekit.org.webrtc.Camera2Enumerator
import livekit.org.webrtc.CameraVideoCapturer
import livekit.org.webrtc.DataChannel
import livekit.org.webrtc.DefaultVideoDecoderFactory
import livekit.org.webrtc.DefaultVideoEncoderFactory
import livekit.org.webrtc.EglBase
import livekit.org.webrtc.IceCandidate
import livekit.org.webrtc.MediaConstraints
import livekit.org.webrtc.MediaStream
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import livekit.org.webrtc.RtpReceiver
import livekit.org.webrtc.RtpParameters
import livekit.org.webrtc.RtpTransceiver
import livekit.org.webrtc.SdpObserver
import livekit.org.webrtc.SessionDescription
import livekit.org.webrtc.SurfaceTextureHelper
import livekit.org.webrtc.VideoTrack
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Capture + encode preset the server sends on join. */
data class PFStreamKitPublishPreset(val quality: String, val width: Int, val height: Int, val fps: Int, val maxBitrate: Int, val audioBitrate: Int)

data class PFStreamKitTrackInfo(
    val sid: String,
    val cid: String?,
    val kind: String,
    val source: String,
    val muted: Boolean,
    val participant: String?,
    val mimeType: String?
)

data class PFStreamKitParticipant(
    val identity: String,
    val name: String?,
    val metadata: String?,
    val kind: String,
    val tracks: List<PFStreamKitTrackInfo>,
    val canPublish: Boolean,
    val canSubscribe: Boolean = true,
    val canPublishData: Boolean = true
)

/** A room `data` message. [payload] is the raw JSON text of the payload (object, string or other value). */
data class PFStreamKitData(val from: String?, val topic: String?, val payload: String)

data class PFStreamKitRemoteVideo(
    val sid: String,
    val identity: String,
    val source: String,
    val track: VideoTrack
)

private fun JSONObject.optStringOrNull(key: String): String? = if (has(key) && !isNull(key)) optString(key) else null

/**
 * One Stream Kit room connection. Call it from the main thread; all StateFlows are updated there too.
 *
 *  - one PeerConnection sends: the client offers, the server answers (camera and microphone)
 *  - one PeerConnection receives: the server offers, the client answers (stream id = identity, track id = SID)
 *  - signaling is JSON over a WebSocket
 */
class PFStreamKitRoom(context: Context) {
    companion object {
        private const val TAG = "PFStreamKit"

        /** Shared EGL context: pass `eglBase.eglBaseContext` to SurfaceViewRenderer.init. */
        val eglBase: EglBase by lazy { EglBase.create() }

        @Volatile private var factoryInstance: PeerConnectionFactory? = null

        private fun factory(context: Context): PeerConnectionFactory = factoryInstance ?: synchronized(this) {
            factoryInstance ?: run {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions()
                )
                PeerConnectionFactory.builder()
                    .setVideoEncoderFactory(DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true))
                    .setVideoDecoderFactory(DefaultVideoDecoderFactory(eglBase.eglBaseContext))
                    .createPeerConnectionFactory()
                    .also { factoryInstance = it }
            }
        }
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).build()

    private val _state = MutableStateFlow("idle") // idle | connecting | connected | disconnected | error
    val state: StateFlow<String> = _state.asStateFlow()
    private val _participants = MutableStateFlow<List<PFStreamKitParticipant>>(emptyList())
    val participants: StateFlow<List<PFStreamKitParticipant>> = _participants.asStateFlow()
    private val _remoteVideos = MutableStateFlow<List<PFStreamKitRemoteVideo>>(emptyList())
    val remoteVideos: StateFlow<List<PFStreamKitRemoteVideo>> = _remoteVideos.asStateFlow()
    private val _localVideo = MutableStateFlow<VideoTrack?>(null)
    val localVideo: StateFlow<VideoTrack?> = _localVideo.asStateFlow()
    private val _micMuted = MutableStateFlow(false)
    val micMuted: StateFlow<Boolean> = _micMuted.asStateFlow()
    private val _cameraMuted = MutableStateFlow(false)
    val cameraMuted: StateFlow<Boolean> = _cameraMuted.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()
    private val _roomMetadata = MutableStateFlow<String?>(null)
    val roomMetadata: StateFlow<String?> = _roomMetadata.asStateFlow()
    private val _activeSpeakers = MutableStateFlow<List<String>>(emptyList())
    val activeSpeakers: StateFlow<List<String>> = _activeSpeakers.asStateFlow()
    private val _connectionQuality = MutableStateFlow<Map<String, String>>(emptyMap()) // identity → excellent | good | poor | lost
    val connectionQuality: StateFlow<Map<String, String>> = _connectionQuality.asStateFlow()
    private val _canPublish = MutableStateFlow(false)
    val canPublish: StateFlow<Boolean> = _canPublish.asStateFlow()
    /** True while the server holds our mic/camera muted; our own unmute is refused until it clears. */
    private val _micServerMuted = MutableStateFlow(false)
    val micServerMuted: StateFlow<Boolean> = _micServerMuted.asStateFlow()
    private val _cameraServerMuted = MutableStateFlow(false)
    val cameraServerMuted: StateFlow<Boolean> = _cameraServerMuted.asStateFlow()
    private val _data = MutableSharedFlow<PFStreamKitData>(extraBufferCapacity = 64)
    val dataReceived: SharedFlow<PFStreamKitData> = _data.asSharedFlow()
    /** Emits when the server flips our publish permission (co-host approved = true, removed = false). */
    private val _publishPermission = MutableSharedFlow<Boolean>(extraBufferCapacity = 4)
    val publishPermissionChanged: SharedFlow<Boolean> = _publishPermission.asSharedFlow()

    var selfIdentity: String? = null
        private set
    var roomName: String? = null
        private set

    private var ws: WebSocket? = null
    private var pub: PeerConnection? = null
    private var sub: PeerConnection? = null
    private var iceServers: List<PeerConnection.IceServer> = emptyList()
    private var forceRelay = false
    /** Capture and encode settings sent by the server; null means 720p30. */
    var publishPreset: PFStreamKitPublishPreset? = null
        private set
    private var capturer: CameraVideoCapturer? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var localAudio: AudioTrack? = null
    private val localSids = mutableMapOf<String, String>() // cid → sid
    private val pendingCandidates = mutableMapOf<String, MutableList<IceCandidate>>() // target → candidates waiting for remote SDP
    /** True when we left on purpose or the server told us to leave; such a disconnect is not retried. */
    var closedByUser = false
        private set

    /** Connect with the `url` and `token` your server got from Stream Kit. */
    fun connect(serverUrl: String, token: String) {
        ws?.let { old -> // never keep two connections
            ws = null
            teardown()
            old.close(1000, "leave")
        }
        closedByUser = false
        _state.value = "connecting"
        val sep = if (serverUrl.contains("?")) "&" else "?"
        val url = "$serverUrl${sep}access_token=${URLEncoder.encode(token, "UTF-8")}"
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val m = runCatching { JSONObject(text) }.getOrNull() ?: return
                main.post { if (webSocket === ws) handle(m) } // ignore an earlier connection
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post {
                    if (webSocket !== ws) return@post
                    if (!closedByUser) {
                        _state.value = "disconnected"
                        _lastError.value = if (response?.code == 401) "Token rejected (401)" else (t.message ?: "Connection failed")
                    }
                    teardown()
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post {
                    if (webSocket !== ws) return@post
                    if (!closedByUser) _state.value = "disconnected"
                    teardown()
                }
            }
        })
    }

    /** WebRTC plays as voice audio, so without this viewers would hear the stream from the earpiece. */
    private fun useSpeaker() {
        (appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.let {
            it.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            it.isSpeakerphoneOn = true
        }
    }

    private fun send(m: JSONObject) {
        ws?.send(m.toString())
    }

    private fun msg(type: String) = JSONObject().put("type", type)

    private fun makePC(target: String): PeerConnection? {
        val cfg = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            if (forceRelay) iceTransportsType = PeerConnection.IceTransportsType.RELAY
        }
        return factory(appContext).createPeerConnection(cfg, Observer(target))
    }

    private fun handle(m: JSONObject) {
        when (m.optString("type")) {
            "joined" -> {
                val self = m.optJSONObject("participant")?.let(::parseParticipant)
                selfIdentity = self?.identity
                roomName = m.optStringOrNull("room")
                val ice = m.optJSONArray("iceServers") ?: JSONArray()
                iceServers = (0 until ice.length()).map { i ->
                    val s = ice.getJSONObject(i)
                    val urls = s.optJSONArray("urls") ?: JSONArray()
                    PeerConnection.IceServer.builder((0 until urls.length()).map { urls.getString(it) })
                        .setUsername(s.optString("username", ""))
                        .setPassword(s.optString("credential", ""))
                        .createIceServer()
                }
                forceRelay = m.optBoolean("forceRelay", false)
                publishPreset = m.optJSONObject("publish")?.let {
                    PFStreamKitPublishPreset(
                        quality = it.optString("quality", ""),
                        width = it.optInt("width", 1280).takeIf { v -> v > 0 } ?: 1280,
                        height = it.optInt("height", 720).takeIf { v -> v > 0 } ?: 720,
                        fps = it.optInt("fps", 30).takeIf { v -> v > 0 } ?: 30,
                        maxBitrate = it.optInt("maxBitrate", 0),
                        audioBitrate = it.optInt("audioBitrate", 0)
                    )
                }
                _participants.value = (m.optJSONArray("participants") ?: JSONArray()).let { a -> (0 until a.length()).map { parseParticipant(a.getJSONObject(it)) } }
                _roomMetadata.value = m.optStringOrNull("metadata")
                _canPublish.value = self?.canPublish == true
                sub = makePC("subscriber")
                if (_canPublish.value) pub = makePC("publisher")
                useSpeaker()
                _state.value = "connected"
            }
            "offer" -> {
                val pc = sub ?: return
                val sdp = m.optStringOrNull("sdp") ?: return
                pc.setRemoteDescription(object : SdpAdapter() {
                    override fun onSetSuccess() {
                        main.post { flushCandidates("subscriber") }
                        pc.createAnswer(object : SdpAdapter() {
                            override fun onCreateSuccess(desc: SessionDescription) {
                                pc.setLocalDescription(object : SdpAdapter() {
                                    override fun onSetSuccess() {
                                        main.post { send(msg("answer").put("target", "subscriber").put("sdp", desc.description)) }
                                    }
                                }, desc)
                            }
                        }, MediaConstraints())
                    }
                }, SessionDescription(SessionDescription.Type.OFFER, sdp))
            }
            "answer" -> {
                val sdp = m.optStringOrNull("sdp") ?: return
                pub?.setRemoteDescription(object : SdpAdapter() {
                    override fun onSetSuccess() { main.post { flushCandidates("publisher") } }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "candidate" -> {
                val c = m.optJSONObject("candidate") ?: return
                val target = m.optString("target", "publisher")
                val ice = IceCandidate(c.optString("sdpMid", "0"), c.optInt("sdpMLineIndex", 0), c.optString("candidate"))
                val pc = if (target == "subscriber") sub else pub
                if (pc?.remoteDescription == null) pendingCandidates.getOrPut(target) { mutableListOf() }.add(ice)
                else pc.addIceCandidate(ice)
            }
            "participantJoined" -> m.optJSONObject("participant")?.let(::parseParticipant)?.let { p ->
                _participants.value = _participants.value.filter { it.identity != p.identity } + p
            }
            "participantLeft" -> m.optJSONObject("participant")?.optString("identity")?.let { id ->
                _participants.value = _participants.value.filter { it.identity != id }
                _remoteVideos.value = _remoteVideos.value.filter { it.identity != id }
            }
            "trackPublished" -> {
                val t = m.optJSONObject("track")?.let(::parseTrack) ?: return
                if (t.participant == selfIdentity) { t.cid?.let { localSids[it] = t.sid }; return }
                _participants.value = _participants.value.map { p ->
                    if (p.identity == t.participant && p.tracks.none { it.sid == t.sid }) p.copy(tracks = p.tracks + t) else p
                }
                _remoteVideos.value = _remoteVideos.value.map { v ->
                    if (v.sid == t.sid) v.copy(identity = t.participant ?: v.identity, source = t.source) else v
                }
            }
            "trackUnpublished" -> {
                val t = m.optJSONObject("track")?.let(::parseTrack) ?: return
                _remoteVideos.value = _remoteVideos.value.filter { it.sid != t.sid }
                _participants.value = _participants.value.map { p -> p.copy(tracks = p.tracks.filter { it.sid != t.sid }) }
            }
            "trackMuted" -> {
                val t = m.optJSONObject("track")?.let(::parseTrack) ?: return
                _participants.value = _participants.value.map { p -> p.copy(tracks = p.tracks.map { if (it.sid == t.sid) t else it }) }
            }
            "leave" -> {
                closedByUser = true
                _state.value = "disconnected"
                _lastError.value = m.optStringOrNull("reason")
                teardown()
            }
            "mute" -> {
                // Server-forced mute of one of our tracks.
                val sid = m.optStringOrNull("sid") ?: return
                if (!m.has("muted")) return
                val muted = m.optBoolean("muted")
                val server = m.optString("reason") == "server"
                val cid = localSids.entries.firstOrNull { it.value == sid }?.key
                val audio = localAudio
                val video = _localVideo.value
                if (audio != null && cid == audio.id()) {
                    audio.setEnabled(!muted)
                    _micMuted.value = muted
                    if (server) _micServerMuted.value = muted else if (!muted) _micServerMuted.value = false
                } else if (video != null && cid == video.id()) {
                    video.setEnabled(!muted)
                    _cameraMuted.value = muted
                    if (server) _cameraServerMuted.value = muted else if (!muted) _cameraServerMuted.value = false
                }
            }
            "participantUpdated" -> {
                val p = m.optJSONObject("participant")?.let(::parseParticipant) ?: return
                if (p.identity == selfIdentity) {
                    val was = _canPublish.value
                    _canPublish.value = p.canPublish
                    if (p.canPublish && !was) {
                        if (pub == null) pub = makePC("publisher")
                        _publishPermission.tryEmit(true)
                    } else if (!p.canPublish && was) {
                        stopPublishing()
                        _publishPermission.tryEmit(false)
                    }
                } else {
                    val list = _participants.value
                    _participants.value = if (list.any { it.identity == p.identity }) list.map { if (it.identity == p.identity) p else it } else list + p
                }
            }
            "roomUpdated" -> _roomMetadata.value = m.optStringOrNull("metadata")
            "speakersChanged" -> {
                val a = m.optJSONArray("speakers") ?: JSONArray()
                _activeSpeakers.value = (0 until a.length()).map { a.getJSONObject(it) }
                    .filter { it.optBoolean("active", true) }.map { it.optString("identity") }
            }
            "connectionQuality" -> {
                val a = m.optJSONArray("quality") ?: JSONArray()
                val q = _connectionQuality.value.toMutableMap()
                for (i in 0 until a.length()) a.getJSONObject(i).let { q[it.optString("identity")] = it.optString("quality") }
                _connectionQuality.value = q
            }
            "data" -> {
                val raw = m.opt("payload")
                val payload = when (raw) {
                    null, JSONObject.NULL -> ""
                    is String -> JSONObject.quote(raw)
                    else -> raw.toString()
                }
                _data.tryEmit(PFStreamKitData(m.optStringOrNull("from"), m.optStringOrNull("topic"), payload))
            }
            "error" -> _lastError.value = m.optStringOrNull("error")
        }
    }

    /** Stop camera/mic and reset the publisher connection (permission removed, or a co-host leaves the stage). */
    fun stopPublishing() {
        localSids.values.forEach { send(msg("unpublish").put("sid", it)) }
        runCatching { capturer?.stopCapture() }
        capturer?.dispose()
        capturer = null
        textureHelper?.dispose()
        textureHelper = null
        pub?.dispose()
        pub = if (_canPublish.value) makePC("publisher") else null
        _localVideo.value = null
        localAudio = null
        localSids.clear()
        _micMuted.value = false
        _cameraMuted.value = false
        _micServerMuted.value = false
        _cameraServerMuted.value = false
    }

    private fun flushCandidates(target: String) {
        val pc = (if (target == "subscriber") sub else pub) ?: return
        pendingCandidates.remove(target)?.forEach { pc.addIceCandidate(it) }
    }

    private fun parseTrack(o: JSONObject) = PFStreamKitTrackInfo(
        sid = o.optString("sid"),
        cid = o.optStringOrNull("cid"),
        kind = o.optString("kind"),
        source = o.optString("source", "camera"),
        muted = o.optBoolean("muted", false),
        participant = o.optStringOrNull("participant"),
        mimeType = o.optStringOrNull("mimeType")
    )

    private fun parseParticipant(o: JSONObject) = PFStreamKitParticipant(
        identity = o.optString("identity"),
        name = o.optStringOrNull("name"),
        metadata = o.optStringOrNull("metadata"),
        kind = o.optString("kind", "standard"),
        tracks = (o.optJSONArray("tracks") ?: JSONArray()).let { a -> (0 until a.length()).map { parseTrack(a.getJSONObject(it)) } },
        canPublish = o.optBoolean("canPublish", false),
        canSubscribe = o.optBoolean("canSubscribe", true),
        canPublishData = o.optBoolean("canPublishData", true)
    )

    // ---------- Publishing ----------

    /** Publish camera + microphone. Needs CAMERA + RECORD_AUDIO permissions, and state == "connected". */
    fun enableCameraAndMicrophone(frontCamera: Boolean = true) {
        val pc = pub ?: run { _lastError.value = "This token cannot publish"; return }
        val f = factory(appContext)
        val streamIds = listOf(selfIdentity ?: "local")

        val audio = f.createAudioTrack("mic-" + UUID.randomUUID().toString().take(8), f.createAudioSource(MediaConstraints()))
        localAudio = audio
        send(msg("addTrack").put("track", JSONObject().put("cid", audio.id()).put("kind", "audio").put("source", "microphone")))
        val preset = publishPreset
        val audioEnc = preset?.audioBitrate?.takeIf { it > 0 }?.let { br ->
            listOf(RtpParameters.Encoding(null, true, null).apply { maxBitrateBps = br })
        }
        pc.addTransceiver(audio, if (audioEnc != null)
            RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streamIds, audioEnc)
        else RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streamIds))

        val enumerator = Camera2Enumerator(appContext)
        val name = enumerator.deviceNames.firstOrNull { if (frontCamera) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
            ?: enumerator.deviceNames.firstOrNull()
        if (name != null) {
            val cap = enumerator.createCapturer(name, null)
            val source = f.createVideoSource(false)
            val helper = SurfaceTextureHelper.create("PFStreamKitCapture", eglBase.eglBaseContext)
            cap.initialize(helper, appContext, source.capturerObserver)
            // 720p30 when the server sends no preset.
            cap.startCapture(preset?.width ?: 1280, preset?.height ?: 720, preset?.fps ?: 30)
            capturer = cap
            textureHelper = helper
            val video = f.createVideoTrack("cam-" + UUID.randomUUID().toString().take(8), source)
            _localVideo.value = video
            send(msg("addTrack").put("track", JSONObject().put("cid", video.id()).put("kind", "video").put("source", "camera")))
            val videoEnc = preset?.takeIf { it.maxBitrate > 0 }?.let { pr ->
                listOf(RtpParameters.Encoding(null, true, null).apply { maxBitrateBps = pr.maxBitrate; maxFramerate = pr.fps })
            }
            pc.addTransceiver(video, if (videoEnc != null)
                RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streamIds, videoEnc)
            else RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, streamIds))
        } else {
            _lastError.value = "No camera found"
        }
        renegotiatePublisher()
    }

    fun switchCamera() {
        capturer?.switchCamera(null)
    }

    private fun renegotiatePublisher() {
        val pc = pub ?: return
        pc.createOffer(object : SdpAdapter() {
            override fun onCreateSuccess(desc: SessionDescription) {
                pc.setLocalDescription(object : SdpAdapter() {
                    override fun onSetSuccess() {
                        main.post { send(msg("offer").put("target", "publisher").put("sdp", desc.description)) }
                    }
                }, desc)
            }
        }, MediaConstraints())
    }

    fun setMicMuted(muted: Boolean) {
        if (!muted && _micServerMuted.value) { _lastError.value = "The host muted your microphone"; return }
        localAudio?.setEnabled(!muted)
        _micMuted.value = muted
        localAudio?.id()?.let { localSids[it] }?.let { send(msg("mute").put("sid", it).put("muted", muted)) }
    }

    fun setCameraMuted(muted: Boolean) {
        if (!muted && _cameraServerMuted.value) { _lastError.value = "The host turned off your camera"; return }
        _localVideo.value?.setEnabled(!muted)
        _cameraMuted.value = muted
        _localVideo.value?.id()?.let { localSids[it] }?.let { send(msg("mute").put("sid", it).put("muted", muted)) }
    }

    /** Send a data message to everyone (or to [destinations]). */
    fun sendData(payload: Any, topic: String? = null, destinations: List<String> = emptyList()) {
        val m = msg("data").put("payload", payload)
        topic?.let { m.put("topic", it) }
        if (destinations.isNotEmpty()) m.put("destinationIdentities", JSONArray(destinations))
        send(m)
    }

    /** Connection details as JSON, for support and bug reports. */
    fun diagnostics(): String = JSONObject()
        .put("provider", "pubfuse")
        .put("room", roomName ?: "")
        .put("self", selfIdentity ?: "")
        .put("state", _state.value)
        .put("publisher", pub?.let { "${it.connectionState()}/ice ${it.iceConnectionState()}" } ?: "none")
        .put("subscriber", sub?.let { "${it.connectionState()}/ice ${it.iceConnectionState()}" } ?: "none")
        .put("participants", JSONArray(_participants.value.map { p ->
            JSONObject().put("identity", p.identity).put("tracks", JSONArray(p.tracks.map { "${it.source}:${it.sid}" }))
        }))
        .put("remoteVideos", JSONArray(_remoteVideos.value.map { it.sid }))
        .put("lastError", _lastError.value ?: "")
        .toString(2)

    fun disconnect() {
        closedByUser = true
        send(msg("leave"))
        teardown()
        val old = ws
        ws = null
        old?.close(1000, "leave")
        _state.value = "disconnected"
    }

    private fun teardown() {
        runCatching { capturer?.stopCapture() }
        capturer?.dispose()
        capturer = null
        textureHelper?.dispose()
        textureHelper = null
        pub?.dispose()
        sub?.dispose()
        pub = null
        sub = null
        pendingCandidates.clear()
        _localVideo.value = null
        localAudio = null
        localSids.clear()
        _micMuted.value = false
        _cameraMuted.value = false
        _micServerMuted.value = false
        _cameraServerMuted.value = false
        _canPublish.value = false
        _activeSpeakers.value = emptyList()
        _connectionQuality.value = emptyMap()
        _participants.value = emptyList()
        _remoteVideos.value = emptyList()
        (appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode = AudioManager.MODE_NORMAL
    }

    private inner class Observer(private val target: String) : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) {
            main.post {
                send(msg("candidate").put("target", target).put("candidate", JSONObject()
                    .put("candidate", candidate.sdp)
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)))
            }
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
            Log.d(TAG, "$target ice=$newState")
            if (newState == PeerConnection.IceConnectionState.FAILED) {
                main.post { _lastError.value = "Media connection failed (ICE). A TURN server may be required." }
            }
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            if (target != "subscriber") return
            val track = transceiver.receiver.track() as? VideoTrack ?: return
            val sid = track.id()
            main.post {
                val owner = _participants.value.firstOrNull { p -> p.tracks.any { it.sid == sid } }
                val source = owner?.tracks?.firstOrNull { it.sid == sid }?.source ?: "camera"
                _remoteVideos.value = _remoteVideos.value.filter { it.sid != sid } +
                    PFStreamKitRemoteVideo(sid, owner?.identity ?: "unknown", source, track)
            }
        }

        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) {
            // Unified Plan delivers via onTrack; use the stream id (= identity) to fix the owner if the roster lagged.
            val track = receiver.track() as? VideoTrack ?: return
            val identity = streams.firstOrNull()?.id ?: return
            main.post {
                _remoteVideos.value = _remoteVideos.value.map { if (it.sid == track.id() && it.identity == "unknown") it.copy(identity = identity) else it }
            }
        }

        override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
        override fun onIceConnectionReceivingChange(receiving: Boolean) {}
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) {}
        override fun onAddStream(stream: MediaStream) {}
        override fun onRemoveStream(stream: MediaStream) {}
        override fun onDataChannel(dataChannel: DataChannel) {}
        override fun onRenegotiationNeeded() {}
    }

    private open class SdpAdapter : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) { Log.w(TAG, "SDP create failed: $error") }
        override fun onSetFailure(error: String?) { Log.w(TAG, "SDP set failed: $error") }
    }
}
