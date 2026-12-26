package com.audiostream.chat

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.HapticFeedbackConstants
import android.view.View
import android.widget.ImageButton
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class CallActivity : AppCompatActivity(), WebRtcCallManager.StateListener {
    private val timerHandler = Handler(Looper.getMainLooper())
    private lateinit var tvAvatar: TextView
    private lateinit var tvName: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvQuality: TextView
    private lateinit var tvPeerMuted: TextView
    private lateinit var tvRecBadge: TextView
    private lateinit var btnRecord: TextView
    private lateinit var viewGlow: View
    private lateinit var tvFloatingRx: TextView
    private lateinit var rowActive: View
    private lateinit var rowIncoming: View
    private lateinit var rowReactions: View
    private lateinit var btnMute: ImageButton
    private lateinit var tvMuteLabel: TextView
    private lateinit var btnAudioRoute: ImageButton
    private lateinit var tvAudioRouteLabel: TextView

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            if (WebRtcCallManager.getState().phase == CallUiPhase.INCOMING_RINGING) {
                WebRtcCallManager.acceptIncomingCall(this)
            }
            requestBluetoothPermissionIfNeeded()
        } else {
            Toast.makeText(this, "Microphone permission is required", Toast.LENGTH_SHORT).show()
            WebRtcCallManager.endCall("no_mic_perm")
            finish()
        }
    }

    private val bluetoothPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            WebRtcCallManager.refreshAudioRoute()
        }
    }

    private val timerRunnable = object : Runnable {
        override fun run() {
            val s = WebRtcCallManager.getState()
            if (s.phase == CallUiPhase.ACTIVE && s.connectedAtMs > 0L) {
                val sec = ((System.currentTimeMillis() - s.connectedAtMs) / 1000L).coerceAtLeast(0L)
                tvStatus.text = "%d:%02d".format(sec / 60, sec % 60)
                timerHandler.postDelayed(this, 1000L)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WebRtcCallManager.init(this)
        setContentView(R.layout.activity_call)
        requestBluetoothPermissionIfNeeded()

        tvAvatar = findViewById(R.id.tvCallAvatar)
        tvName = findViewById(R.id.tvCallName)
        tvStatus = findViewById(R.id.tvCallStatus)
        tvQuality = findViewById(R.id.tvCallQuality)
        tvPeerMuted = findViewById(R.id.tvPeerMutedBadge)
        tvRecBadge = findViewById(R.id.tvRecBadge)
        btnRecord = findViewById(R.id.btnCallRecord)
        viewGlow = findViewById(R.id.viewVoiceGlow)

        btnRecord.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            val active = WebRtcCallManager.toggleRecording(this)
            Toast.makeText(
                this,
                if (active) "Recording started (visible to both)" else "Recording stopped — uploading…",
                Toast.LENGTH_SHORT
            ).show()
        }
        tvFloatingRx = findViewById(R.id.tvCallFloatingReaction)
        rowActive = findViewById(R.id.rowActiveControls)
        rowIncoming = findViewById(R.id.rowIncomingControls)
        rowReactions = findViewById(R.id.rowCallReactions)
        btnMute = findViewById(R.id.btnCallMute)
        tvMuteLabel = findViewById(R.id.tvMuteLabel)
        btnAudioRoute = findViewById(R.id.btnCallAudioRoute)
        tvAudioRouteLabel = findViewById(R.id.tvAudioRouteLabel)

        findViewById<ImageButton>(R.id.btnCallMinimize).setOnClickListener {
            finish() // Returns to chat while call stays alive with slim top bar
        }

        btnMute.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            WebRtcCallManager.toggleMute()
        }

        btnAudioRoute.setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            WebRtcCallManager.cycleAudioRoute()
        }

        findViewById<ImageButton>(R.id.btnCallEnd).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            WebRtcCallManager.endCall("hangup")
        }

        findViewById<ImageButton>(R.id.btnCallAccept).setOnClickListener { v ->
            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
            if (hasMicPermission()) {
                WebRtcCallManager.acceptIncomingCall(this)
            } else {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }

        findViewById<ImageButton>(R.id.btnCallDecline).setOnClickListener {
            WebRtcCallManager.declineIncomingCall(this, "")
        }

        findViewById<View>(R.id.btnCallQuickReply).setOnClickListener {
            val options = arrayOf("Can't talk right now", "Call me in 5 minutes", "Please text me")
            AlertDialog.Builder(this)
                .setTitle("Decline & reply")
                .setItems(options) { _, idx ->
                    WebRtcCallManager.declineIncomingCall(this, options[idx])
                }
                .show()
        }

        mapOf(
            R.id.callRx1 to "👍",
            R.id.callRx2 to "❤️",
            R.id.callRx3 to "😂",
            R.id.callRx4 to "🙏"
        ).forEach { (id, emoji) ->
            findViewById<View>(id).setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                WebRtcCallManager.sendInCallReaction(emoji)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        WebRtcCallManager.addListener(this)
    }

    override fun onStop() {
        timerHandler.removeCallbacks(timerRunnable)
        WebRtcCallManager.removeListener(this)
        super.onStop()
    }

    override fun onCallStateChanged(state: CallState) {
        val name = state.peerName.ifBlank { if (BuildConfig.IS_ADMIN) "Client" else "Support" }
        tvName.text = name
        tvAvatar.text = name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "S"
        tvQuality.text = state.qualityLabel
        tvPeerMuted.visibility = if (state.peerMuted) View.VISIBLE else View.INVISIBLE
        val anyRec = state.isRecording || state.peerRecording
        tvRecBadge.visibility = if (anyRec) View.VISIBLE else View.GONE
        btnRecord.text = if (state.isRecording) "■ Stop" else "● Rec"
        btnRecord.setBackgroundResource(if (state.isRecording) R.drawable.bg_pill_danger else R.drawable.bg_date_pill)
        btnRecord.setTextColor(if (state.isRecording) 0xFFFFFFFF.toInt() else 0xFFFCA5A5.toInt())

        // Smooth voice-activity glow ring driven by WebRTC inbound audioLevel
        val targetScale = if (state.phase == CallUiPhase.ACTIVE) 1f + (state.remoteVoiceLevel * 0.28f) else 1f
        val targetAlpha = if (state.phase == CallUiPhase.ACTIVE) (0.35f + state.remoteVoiceLevel * 0.65f).coerceIn(0.35f, 1f) else 0.35f
        viewGlow.animate().scaleX(targetScale).scaleY(targetScale).alpha(targetAlpha).setDuration(140).start()

        btnMute.setBackgroundResource(if (state.isMuted) R.drawable.bg_circle_active else R.drawable.bg_circle_glass)
        btnMute.setImageResource(if (state.isMuted) R.drawable.ic_mic_off else R.drawable.ic_mic_on)
        btnMute.setColorFilter(if (state.isMuted) 0xFF0F172A.toInt() else 0xFFFFFFFF.toInt())
        tvMuteLabel.text = if (state.isMuted) "Muted" else "Mute"

        when (state.audioRoute) {
            CallAudioRoute.SPEAKER -> {
                btnAudioRoute.setBackgroundResource(R.drawable.bg_circle_active)
                btnAudioRoute.setImageResource(R.drawable.ic_speaker)
                btnAudioRoute.setColorFilter(0xFF0F172A.toInt())
                tvAudioRouteLabel.text = "Speaker"
            }
            CallAudioRoute.BLUETOOTH -> {
                btnAudioRoute.setBackgroundResource(R.drawable.bg_circle_active)
                btnAudioRoute.setImageResource(R.drawable.ic_bluetooth)
                btnAudioRoute.setColorFilter(0xFF0F172A.toInt())
                tvAudioRouteLabel.text = "Bluetooth"
            }
            CallAudioRoute.WIRED -> {
                btnAudioRoute.setBackgroundResource(R.drawable.bg_circle_active)
                btnAudioRoute.setImageResource(R.drawable.ic_headset)
                btnAudioRoute.setColorFilter(0xFF0F172A.toInt())
                tvAudioRouteLabel.text = "Headset"
            }
            CallAudioRoute.EARPIECE -> {
                btnAudioRoute.setBackgroundResource(R.drawable.bg_circle_glass)
                btnAudioRoute.setImageResource(R.drawable.ic_speaker)
                btnAudioRoute.setColorFilter(0xFFFFFFFF.toInt())
                tvAudioRouteLabel.text = "Earpiece"
            }
        }

        timerHandler.removeCallbacks(timerRunnable)
        when (state.phase) {
            CallUiPhase.INCOMING_RINGING -> {
                rowIncoming.visibility = View.VISIBLE
                rowActive.visibility = View.GONE
                rowReactions.visibility = View.GONE
                tvStatus.text = "Incoming voice session"
            }
            CallUiPhase.OUTGOING_RINGING -> {
                rowIncoming.visibility = View.GONE
                rowActive.visibility = View.VISIBLE
                rowReactions.visibility = View.GONE
                tvStatus.text = state.qualityLabel
            }
            CallUiPhase.CONNECTING, CallUiPhase.RECONNECTING -> {
                rowIncoming.visibility = View.GONE
                rowActive.visibility = View.VISIBLE
                rowReactions.visibility = View.GONE
                tvStatus.text = state.qualityLabel
            }
            CallUiPhase.ACTIVE -> {
                rowIncoming.visibility = View.GONE
                rowActive.visibility = View.VISIBLE
                rowReactions.visibility = View.VISIBLE
                timerHandler.post(timerRunnable)
            }
            CallUiPhase.ENDED -> {
                tvStatus.text = when (state.endReason) {
                    "busy" -> "Line busy"
                    "offline" -> "Peer offline"
                    "declined", "rejected" -> "Declined"
                    "ring_timeout" -> "No answer"
                    else -> "Ended"
                }
                rowReactions.visibility = View.GONE
                timerHandler.postDelayed({ finish() }, 600L)
            }
            CallUiPhase.IDLE -> finish()
        }
    }

    override fun onCallReaction(emoji: String) {
        tvFloatingRx.text = emoji
        tvFloatingRx.alpha = 1f
        tvFloatingRx.translationY = 0f
        tvFloatingRx.animate()
            .translationY(-90f)
            .alpha(0f)
            .setDuration(1100L)
            .start()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestBluetoothPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED
        ) {
            bluetoothPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }
}
