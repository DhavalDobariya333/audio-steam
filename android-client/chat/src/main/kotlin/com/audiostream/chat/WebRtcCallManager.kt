package com.audiostream.chat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.UUID

enum class CallUiPhase {
    IDLE, OUTGOING_RINGING, INCOMING_RINGING, CONNECTING, ACTIVE, RECONNECTING, ENDED
}

data class CallState(
    val phase: CallUiPhase = CallUiPhase.IDLE,
    val callId: String = "",
    val clientId: String = "",
    val peerName: String = "",
    val isOutgoing: Boolean = false,
    val isMuted: Boolean = false,
    val peerMuted: Boolean = false,
    val isRecording: Boolean = false,
    val peerRecording: Boolean = false,
    val audioRoute: CallAudioRoute = CallAudioRoute.EARPIECE,
    val connectedAtMs: Long = 0L,
    val qualityLabel: String = "Connecting…",
    val remoteVoiceLevel: Float = 0f,
    val endReason: String = ""
)

/**
 * Production WebRTC audio-only call manager with:
 *  - Opus FEC + DTX + 32kbps speech tuning
 *  - Hardware AEC / NS / AGC
 *  - Dynamic STUN/TURN fetched from /api/v1/chat/ice-servers
 *  - ICE candidate queue before setRemoteDescription
 *  - Automatic ICE restart on Wi-Fi <-> 4G/5G handover
 *  - Live stats polling (RTT / loss + voice activity glow)
 */
object WebRtcCallManager : ChatSocketManager.Listener {
    interface StateListener {
        fun onCallStateChanged(state: CallState)
        fun onCallReaction(emoji: String) {}
    }

    private const val CALL_RING_TIMEOUT_MS = 35_000L
    private const val ICE_RESTART_DELAY_MS = 3_000L
    private const val MAX_ICE_RESTARTS = 3
    private const val STATS_INTERVAL_MS = 1_200L

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<StateListener>()
    private val pendingIce = mutableListOf<IceCandidate>()
    private val api = ChatApiClient()

    private var appContext: Context? = null
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var audioSource: AudioSource? = null
    private var localAudioTrack: AudioTrack? = null
    private var callRecorder: CallRecorder? = null
    private var audioRouter: CallAudioRouter? = null
    private var state = CallState()
    private var remoteDescSet = false
    private var iceRestartCount = 0
    private var initialized = false
    private var isAppForeground = false

    private val ringTimeoutRunnable = Runnable {
        if (state.phase == CallUiPhase.OUTGOING_RINGING || state.phase == CallUiPhase.INCOMING_RINGING) {
            endCall("ring_timeout")
        }
    }

    private val iceRestartRunnable = Runnable {
        if (state.phase == CallUiPhase.RECONNECTING && iceRestartCount < MAX_ICE_RESTARTS) {
            iceRestartCount += 1
            createAndSendOffer(iceRestart = true)
        } else if (state.phase == CallUiPhase.RECONNECTING) {
            endCall("network_lost")
        }
    }

    private val statsRunnable = object : Runnable {
        override fun run() {
            val pc = peerConnection ?: return
            if (state.phase != CallUiPhase.ACTIVE && state.phase != CallUiPhase.RECONNECTING) return
            pc.getStats { report ->
                var rttMs = -1.0
                var voiceLevel = 0f
                var packetsLost = 0L
                var packetsReceived = 0L
                for (stats in report.statsMap.values) {
                    when (stats.type) {
                        "candidate-pair" -> {
                            val st = stats.members["state"]?.toString()
                            if (st == "succeeded") {
                                val rtt = (stats.members["currentRoundTripTime"] as? Number)?.toDouble()
                                if (rtt != null) rttMs = rtt * 1000.0
                            }
                        }
                        "inbound-rtp" -> {
                            val kind = stats.members["kind"]?.toString() ?: stats.members["mediaType"]?.toString()
                            if (kind == "audio") {
                                (stats.members["packetsLost"] as? Number)?.let { packetsLost = it.toLong() }
                                (stats.members["packetsReceived"] as? Number)?.let { packetsReceived = it.toLong() }
                                (stats.members["audioLevel"] as? Number)?.let { voiceLevel = it.toFloat().coerceIn(0f, 1f) }
                            }
                        }
                        "media-source" -> {
                            val kind = stats.members["kind"]?.toString()
                            if (kind == "audio" && voiceLevel < 0.05f) {
                                // Keep subtle fallback minimal
                            }
                        }
                    }
                }
                val lossPct = if (packetsReceived + packetsLost > 0L) {
                    (packetsLost * 100.0) / (packetsReceived + packetsLost)
                } else 0.0
                val label = when {
                    state.phase == CallUiPhase.RECONNECTING -> "Reconnecting…"
                    rttMs < 0 -> "Connected"
                    rttMs < 140 && lossPct < 3 -> "Good · ${rttMs.toInt()}ms"
                    rttMs < 300 && lossPct < 8 -> "Fair · ${rttMs.toInt()}ms"
                    else -> "Weak · ${rttMs.toInt()}ms"
                }
                mainHandler.post {
                    updateState(state.copy(qualityLabel = label, remoteVoiceLevel = voiceLevel))
                }
            }
            mainHandler.postDelayed(this, STATS_INTERVAL_MS)
        }
    }

    fun getState(): CallState = state
    fun hasActiveCall(): Boolean =
        state.phase != CallUiPhase.IDLE && state.phase != CallUiPhase.ENDED

    fun setAppForeground(fg: Boolean) { isAppForeground = fg }

    fun init(context: Context) {
        if (initialized) return
        initialized = true
        appContext = context.applicationContext
        ChatSocketManager.addListener(this)
    }

    fun addListener(l: StateListener) {
        listeners.add(l)
        l.onCallStateChanged(state)
    }

    fun removeListener(l: StateListener) { listeners.remove(l) }

    fun startOutgoingCall(context: Context, clientId: String, peerName: String): Boolean {
        init(context)
        if (hasActiveCall()) return false
        val callId = "call_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        updateState(
            CallState(
                phase = CallUiPhase.OUTGOING_RINGING,
                callId = callId,
                clientId = clientId,
                peerName = peerName,
                isOutgoing = true,
                qualityLabel = "Calling…"
            )
        )
        scheduleRingTimeout()
        val sent = ChatSocketManager.sendJson(JSONObject().apply {
            put("type", "call_invite")
            put("call_id", callId)
            put("client_id", clientId)
        })
        if (!sent) {
            finishLocally("offline")
            return false
        }
        return true
    }

    fun acceptIncomingCall(context: Context) {
        init(context)
        if (state.phase != CallUiPhase.INCOMING_RINGING) return
        cancelRingTimeout()
        audioRouter?.stopRingingVibrate()
        clearIncomingNotification(context)
        updateState(state.copy(phase = CallUiPhase.CONNECTING, qualityLabel = "Connecting…"))
        CallForegroundService.start(context, state.peerName)
        ensureAudioRouter(context).start()
        audioRouter?.pulseShort()
        ChatSocketManager.sendJson(JSONObject().apply {
            put("type", "call_accept")
            put("call_id", state.callId)
        })
        preparePeerConnection(context, isCaller = false)
    }

    fun declineIncomingCall(context: Context, quickReply: String = "") {
        if (state.phase != CallUiPhase.INCOMING_RINGING) return
        clearIncomingNotification(context)
        ChatSocketManager.sendJson(JSONObject().apply {
            put("type", "call_reject")
            put("call_id", state.callId)
            if (quickReply.isNotBlank()) put("quick_reply", quickReply)
        })
        finishLocally("declined")
    }

    fun toggleMute(): Boolean {
        val next = !state.isMuted
        localAudioTrack?.setEnabled(!next)
        updateState(state.copy(isMuted = next))
        ChatSocketManager.sendJson(JSONObject().apply {
            put("type", "call_mute")
            put("call_id", state.callId)
            put("muted", next)
        })
        return next
    }

    /** Consented call recording toggle — immediately notifies BOTH participants (REC badge). */
    fun toggleRecording(context: Context): Boolean {
        if (state.phase != CallUiPhase.ACTIVE) return false
        val rec = callRecorder ?: CallRecorder(context.applicationContext).also { callRecorder = it }
        return if (!state.isRecording) {
            val started = rec.start(state.callId)
            if (started) {
                updateState(state.copy(isRecording = true))
                ChatSocketManager.sendJson(JSONObject().apply {
                    put("type", "call_recording")
                    put("call_id", state.callId)
                    put("recording", true)
                })
            }
            started
        } else {
            val savedFile = rec.stop()
            updateState(state.copy(isRecording = false))
            ChatSocketManager.sendJson(JSONObject().apply {
                put("type", "call_recording")
                put("call_id", state.callId)
                put("recording", false)
            })
            if (savedFile != null) {
                uploadRecordingAsync(context, state.callId, state.clientId, currentDurationSec(), savedFile)
            }
            false
        }
    }

    private fun currentDurationSec(): Int =
        if (state.connectedAtMs > 0L) ((System.currentTimeMillis() - state.connectedAtMs) / 1000L).toInt().coerceAtLeast(0) else 0

    private fun uploadRecordingAsync(
        context: Context,
        callId: String,
        clientId: String,
        durationSec: Int,
        file: java.io.File
    ) {
        val appCtx = context.applicationContext
        CoroutineScope(Dispatchers.IO).launch {
            val res = api.uploadCallRecording(
                ChatPrefs.getServerUrl(appCtx),
                ChatPrefs.getToken(appCtx),
                callId,
                clientId,
                durationSec,
                file
            )
            if (res.ok) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
    }

    fun cycleAudioRoute(): CallAudioRoute {
        val next = audioRouter?.cycleRoute() ?: CallAudioRoute.EARPIECE
        updateState(state.copy(audioRoute = next))
        return next
    }

    fun refreshAudioRoute() {
        audioRouter?.refreshPreferredRoute()
    }

    fun sendInCallReaction(emoji: String) {
        if (!hasActiveCall()) return
        ChatSocketManager.sendJson(JSONObject().apply {
            put("type", "call_reaction")
            put("call_id", state.callId)
            put("emoji", emoji)
        })
        for (l in listeners) l.onCallReaction(emoji)
    }

    fun endCall(reason: String = "hangup") {
        val id = state.callId
        if (id.isNotBlank()) {
            ChatSocketManager.sendJson(JSONObject().apply {
                put("type", "call_end")
                put("call_id", id)
                put("reason", reason)
            })
        }
        finishLocally(reason)
    }

    // ── WebSocket Signaling Handler ──

    override fun onEvent(type: String, json: JSONObject) {
        val ctx = appContext ?: return
        when (type) {
            "call_created" -> {
                if (state.isOutgoing && state.callId == json.optString("call_id")) {
                    updateState(state.copy(qualityLabel = "Ringing…"))
                }
            }
            "call_invite" -> {
                val incomingId = json.optString("call_id", "")
                if (hasActiveCall() && state.callId != incomingId) {
                    ChatSocketManager.sendJson(JSONObject().apply {
                        put("type", "call_reject")
                        put("call_id", incomingId)
                    })
                    return
                }
                val cid = json.optString("client_id", "")
                val name = json.optString("caller_name", if (BuildConfig.IS_ADMIN) "Client" else "Support")
                updateState(
                    CallState(
                        phase = CallUiPhase.INCOMING_RINGING,
                        callId = incomingId,
                        clientId = cid,
                        peerName = name,
                        isOutgoing = false,
                        qualityLabel = "Incoming voice session"
                    )
                )
                scheduleRingTimeout()
                ChatSocketManager.sendJson(JSONObject().apply {
                    put("type", "call_ringing")
                    put("call_id", incomingId)
                })
                ensureAudioRouter(ctx).startRingingVibrate()
                if (!isAppForeground) {
                    showIncomingNotification(ctx, name)
                }
            }
            "call_ringing" -> {
                if (state.callId == json.optString("call_id")) {
                    updateState(state.copy(qualityLabel = "Ringing…"))
                }
            }
            "call_accept" -> {
                if (state.isOutgoing && state.callId == json.optString("call_id")) {
                    cancelRingTimeout()
                    updateState(state.copy(phase = CallUiPhase.CONNECTING, qualityLabel = "Connecting…"))
                    CallForegroundService.start(ctx, state.peerName)
                    ensureAudioRouter(ctx).start()
                    audioRouter?.pulseShort()
                    preparePeerConnection(ctx, isCaller = true)
                }
            }
            "call_offer" -> {
                if (state.callId != json.optString("call_id")) return
                val sdp = json.optString("sdp", "")
                if (sdp.isBlank()) return
                ensurePeerConnectionReady(ctx) { pc ->
                    pc.setRemoteDescription(object : SimpleSdpObserver() {
                        override fun onSetSuccess() {
                            remoteDescSet = true
                            drainPendingIce()
                            pc.createAnswer(object : SimpleSdpObserver() {
                                override fun onCreateSuccess(desc: SessionDescription?) {
                                    if (desc == null) return
                                    val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))
                                    pc.setLocalDescription(SimpleSdpObserver(), tuned)
                                    ChatSocketManager.sendJson(JSONObject().apply {
                                        put("type", "call_answer")
                                        put("call_id", state.callId)
                                        put("sdp", tuned.description)
                                    })
                                }
                            }, MediaConstraints())
                        }
                    }, SessionDescription(SessionDescription.Type.OFFER, sdp))
                }
            }
            "call_answer" -> {
                if (state.callId != json.optString("call_id")) return
                val sdp = json.optString("sdp", "")
                if (sdp.isBlank()) return
                peerConnection?.setRemoteDescription(object : SimpleSdpObserver() {
                    override fun onSetSuccess() {
                        remoteDescSet = true
                        drainPendingIce()
                    }
                }, SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "call_ice" -> {
                if (state.callId != json.optString("call_id")) return
                val candStr = json.optString("candidate", "")
                if (candStr.isBlank()) return
                val cand = IceCandidate(
                    json.optString("sdp_mid", ""),
                    json.optInt("sdp_mline_index", 0),
                    candStr
                )
                if (remoteDescSet && peerConnection != null) {
                    peerConnection?.addIceCandidate(cand)
                } else {
                    pendingIce.add(cand)
                }
            }
            "call_mute" -> {
                if (state.callId == json.optString("call_id")) {
                    updateState(state.copy(peerMuted = json.optBoolean("muted", false)))
                }
            }
            "call_recording" -> {
                if (state.callId == json.optString("call_id")) {
                    updateState(state.copy(peerRecording = json.optBoolean("recording", false)))
                }
            }
            "call_reaction" -> {
                if (state.callId == json.optString("call_id")) {
                    val emoji = json.optString("emoji", "")
                    if (emoji.isNotBlank()) {
                        for (l in listeners) l.onCallReaction(emoji)
                    }
                }
            }
            "call_busy" -> finishLocally("busy")
            "call_unavailable" -> finishLocally("offline")
            "call_cancelled" -> finishLocally(json.optString("reason", "cancelled"))
            "call_end" -> {
                if (state.callId.isBlank() || state.callId == json.optString("call_id")) {
                    finishLocally(json.optString("reason", "ended"))
                }
            }
        }
    }

    // ── WebRTC Setup ──

    private fun ensureFactory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        val adm = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setSamplesReadyCallback { samples ->
                callRecorder?.pushLocalPcm(samples.data, samples.sampleRate, samples.channelCount)
            }
            .createAudioDeviceModule()
        val f = PeerConnectionFactory.builder()
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
        adm.release()
        factory = f
        return f
    }

    private fun preparePeerConnection(context: Context, isCaller: Boolean) {
        CoroutineScope(Dispatchers.IO).launch {
            val iceServers = fetchIceServers(context)
            mainHandler.post {
                if (!hasActiveCall()) return@post
                createPeerConnection(context, iceServers)
                if (isCaller) {
                    createAndSendOffer(iceRestart = false)
                }
            }
        }
    }

    private fun ensurePeerConnectionReady(context: Context, onReady: (PeerConnection) -> Unit) {
        val existing = peerConnection
        if (existing != null) {
            onReady(existing)
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val iceServers = fetchIceServers(context)
            mainHandler.post {
                if (!hasActiveCall()) return@post
                val pc = createPeerConnection(context, iceServers)
                if (pc != null) onReady(pc)
            }
        }
    }

    private fun createPeerConnection(context: Context, iceServers: List<PeerConnection.IceServer>): PeerConnection? {
        val pcf = ensureFactory(context)
        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: IceCandidate?) {
                if (candidate == null) return
                ChatSocketManager.sendJson(JSONObject().apply {
                    put("type", "call_ice")
                    put("call_id", state.callId)
                    put("sdp_mid", candidate.sdpMid)
                    put("sdp_mline_index", candidate.sdpMLineIndex)
                    put("candidate", candidate.sdp)
                })
            }

            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                mainHandler.post {
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED -> {
                            mainHandler.removeCallbacks(iceRestartRunnable)
                            iceRestartCount = 0
                            val connAt = if (state.connectedAtMs > 0L) state.connectedAtMs else System.currentTimeMillis()
                            updateState(state.copy(phase = CallUiPhase.ACTIVE, connectedAtMs = connAt, qualityLabel = "Connected"))
                            mainHandler.removeCallbacks(statsRunnable)
                            mainHandler.post(statsRunnable)
                        }
                        PeerConnection.IceConnectionState.DISCONNECTED -> {
                            if (state.phase == CallUiPhase.ACTIVE) {
                                updateState(state.copy(phase = CallUiPhase.RECONNECTING, qualityLabel = "Reconnecting…"))
                                mainHandler.removeCallbacks(iceRestartRunnable)
                                mainHandler.postDelayed(iceRestartRunnable, ICE_RESTART_DELAY_MS)
                            }
                        }
                        PeerConnection.IceConnectionState.FAILED -> {
                            if (iceRestartCount < MAX_ICE_RESTARTS) {
                                iceRestartCount += 1
                                createAndSendOffer(iceRestart = true)
                            } else {
                                endCall("ice_failed")
                            }
                        }
                        else -> {}
                    }
                }
            }

            override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
            override fun onIceConnectionReceivingChange(b: Boolean) {}
            override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {}
            override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
            override fun onAddStream(s: MediaStream?) {}
            override fun onRemoveStream(s: MediaStream?) {}
            override fun onDataChannel(d: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(r: RtpReceiver?, streams: Array<out MediaStream>?) {}
        }) ?: return null

        val audioConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googHighpassFilter", "true"))
        }
        val src = pcf.createAudioSource(audioConstraints)
        val track = pcf.createAudioTrack("audio_main", src)
        track.setEnabled(!state.isMuted)
        pc.addTrack(track, listOf("quickchat_stream"))

        audioSource = src
        localAudioTrack = track
        peerConnection = pc
        return pc
    }

    private fun createAndSendOffer(iceRestart: Boolean) {
        val pc = peerConnection ?: return
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            if (iceRestart) {
                mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
            }
        }
        pc.createOffer(object : SimpleSdpObserver() {
            override fun onCreateSuccess(desc: SessionDescription?) {
                if (desc == null) return
                val tuned = SessionDescription(desc.type, tuneOpusSdp(desc.description))
                pc.setLocalDescription(SimpleSdpObserver(), tuned)
                ChatSocketManager.sendJson(JSONObject().apply {
                    put("type", "call_offer")
                    put("call_id", state.callId)
                    put("sdp", tuned.description)
                })
            }
        }, constraints)
    }

    private fun drainPendingIce() {
        val pc = peerConnection ?: return
        for (c in pendingIce) pc.addIceCandidate(c)
        pendingIce.clear()
    }

    /** Force Opus FEC + DTX + 32 kbps speech cap for crisp Telegram-style mobile audio. */
    private fun tuneOpusSdp(sdp: String): String {
        val opusLine = Regex("^a=rtpmap:(\\d+) opus/48000/2", RegexOption.MULTILINE).find(sdp) ?: return sdp
        val pt = opusLine.groupValues[1]
        val params = "minptime=10;useinbandfec=1;usedtx=1;maxaveragebitrate=32000;ptime=20"
        val fmtpRegex = Regex("^a=fmtp:$pt (.*)$", RegexOption.MULTILINE)
        return if (fmtpRegex.containsMatchIn(sdp)) {
            sdp.replace(fmtpRegex) { m -> "a=fmtp:$pt ${m.groupValues[1]};$params" }
        } else {
            sdp.replace(opusLine.value, "${opusLine.value}\r\na=fmtp:$pt $params")
        }
    }

    private fun fetchIceServers(context: Context): List<PeerConnection.IceServer> {
        val fallback = listOf(
            PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer(),
            PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer()
        )
        return try {
            val base = ChatPrefs.getServerUrl(context)
            val token = ChatPrefs.getToken(context)
            val req = okhttp3.Request.Builder()
                .url("$base/api/v1/chat/ice-servers")
                .header("Authorization", "Bearer $token")
                .build()
            ChatApiClient.http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return fallback
                val json = JSONObject(resp.body?.string().orEmpty())
                val arr: JSONArray = json.optJSONArray("ice_servers") ?: return fallback
                val out = mutableListOf<PeerConnection.IceServer>()
                for (i in 0 until arr.length()) {
                    val item = arr.getJSONObject(i)
                    val urlsVal = item.opt("urls")
                    val urlsList = mutableListOf<String>()
                    when (urlsVal) {
                        is JSONArray -> for (j in 0 until urlsVal.length()) urlsList.add(urlsVal.getString(j))
                        is String -> if (urlsVal.isNotBlank()) urlsList.add(urlsVal)
                    }
                    if (urlsList.isEmpty()) continue
                    val b = PeerConnection.IceServer.builder(urlsList)
                    val user = item.optString("username", "")
                    val pass = item.optString("credential", "")
                    if (user.isNotBlank() && pass.isNotBlank()) {
                        b.setUsername(user).setPassword(pass)
                    }
                    out.add(b.createIceServer())
                }
                out.ifEmpty { fallback }
            }
        } catch (_: Exception) {
            fallback
        }
    }

    private fun ensureAudioRouter(context: Context): CallAudioRouter {
        audioRouter?.let { return it }
        val r = CallAudioRouter(
            context = context.applicationContext,
            onAudioFocusLost = { lost ->
                if (lost && !state.isMuted && localAudioTrack != null) {
                    localAudioTrack?.setEnabled(false)
                    mainHandler.post { updateState(state.copy(isMuted = true)) }
                }
            },
            onRouteChanged = { route ->
                if (state.audioRoute != route) {
                    updateState(state.copy(audioRoute = route))
                }
            }
        )
        audioRouter = r
        return r
    }

    private fun scheduleRingTimeout() {
        mainHandler.removeCallbacks(ringTimeoutRunnable)
        mainHandler.postDelayed(ringTimeoutRunnable, CALL_RING_TIMEOUT_MS)
    }

    private fun cancelRingTimeout() {
        mainHandler.removeCallbacks(ringTimeoutRunnable)
    }

    private fun finishLocally(reason: String) {
        cancelRingTimeout()
        mainHandler.removeCallbacks(iceRestartRunnable)
        mainHandler.removeCallbacks(statsRunnable)
        remoteDescSet = false
        iceRestartCount = 0
        pendingIce.clear()

        val prev = state
        val stoppedFile = callRecorder?.stop()
        val callDuration = currentDurationSec()

        try { localAudioTrack?.dispose() } catch (_: Exception) {}
        localAudioTrack = null
        try { audioSource?.dispose() } catch (_: Exception) {}
        audioSource = null
        try { peerConnection?.close(); peerConnection?.dispose() } catch (_: Exception) {}
        peerConnection = null

        audioRouter?.pulseShort()
        audioRouter?.stop()
        appContext?.let { ctx ->
            if (stoppedFile != null && prev.callId.isNotBlank()) {
                uploadRecordingAsync(ctx, prev.callId, prev.clientId, callDuration, stoppedFile)
            }
            CallForegroundService.stop(ctx)
            clearIncomingNotification(ctx)
        }

        updateState(prev.copy(phase = CallUiPhase.ENDED, isRecording = false, peerRecording = false, endReason = reason, qualityLabel = reason))
        mainHandler.postDelayed({
            if (state.phase == CallUiPhase.ENDED) {
                updateState(CallState(phase = CallUiPhase.IDLE))
            }
        }, 650L)
    }

    private fun updateState(next: CallState) {
        state = next
        mainHandler.post {
            for (l in listeners.toList()) l.onCallStateChanged(next)
        }
    }

    private fun showIncomingNotification(context: Context, peerName: String) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            mgr.createNotificationChannel(
                NotificationChannel(
                    "chat_incoming_call",
                    "Incoming voice session",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply { enableVibration(true) }
            )
        }
        val openPi = android.app.PendingIntent.getActivity(
            context,
            0,
            Intent(context, CallActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val acceptPi = android.app.PendingIntent.getBroadcast(
            context, 1,
            Intent(context, CallActionReceiver::class.java).apply { action = CallActionReceiver.ACTION_ACCEPT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val declinePi = android.app.PendingIntent.getBroadcast(
            context, 2,
            Intent(context, CallActionReceiver::class.java).apply { action = CallActionReceiver.ACTION_DECLINE },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, "chat_incoming_call")
            .setSmallIcon(R.drawable.ic_chat_launcher)
            .setContentTitle("Voice session")
            .setContentText(peerName)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setAutoCancel(true)
            .setFullScreenIntent(openPi, true)
            .setContentIntent(openPi)
            .addAction(0, "Decline", declinePi)
            .addAction(0, "Accept", acceptPi)
            .build()
        try { mgr.notify(CallActionReceiver.INCOMING_NOTIF_ID, notif) } catch (_: SecurityException) {}
    }

    private fun clearIncomingNotification(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        mgr?.cancel(CallActionReceiver.INCOMING_NOTIF_ID)
    }

    private open class SimpleSdpObserver : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(error: String?) {}
        override fun onSetFailure(error: String?) {}
    }
}
