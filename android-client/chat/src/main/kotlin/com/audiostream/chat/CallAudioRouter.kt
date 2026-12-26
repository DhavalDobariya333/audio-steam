package com.audiostream.chat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat

enum class CallAudioRoute { EARPIECE, WIRED, SPEAKER, BLUETOOTH }

/**
 * Manages call audio routing (Bluetooth / Wired Headset / Earpiece / Speaker),
 * AudioFocus (GSM call safety), WakeLocks (CPU + Wi-Fi + Proximity only on earpiece),
 * mid-call plug/unplug switching, and discreet vibrate-only ringing.
 */
class CallAudioRouter(
    private val context: Context,
    private val onAudioFocusLost: (Boolean) -> Unit,
    private val onRouteChanged: (CallAudioRoute) -> Unit = {}
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var currentRoute: CallAudioRoute = CallAudioRoute.EARPIECE
    private var previousMode: Int = AudioManager.MODE_NORMAL
    private var previousSpeaker: Boolean = false
    private var started = false
    private var focusRequest: AudioFocusRequest? = null

    private var cpuWakeLock: PowerManager.WakeLock? = null
    private var proximityWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val focusChangeListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> onAudioFocusLost(true)
            AudioManager.AUDIOFOCUS_GAIN -> onAudioFocusLost(false)
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (!started) return
            val hasNewBt = addedDevices.any { isBluetoothDevice(it) }
            val hasNewWired = addedDevices.any { isWiredDevice(it) }
            when {
                hasNewBt && hasBluetoothPermission() -> setRoute(CallAudioRoute.BLUETOOTH)
                hasNewWired && currentRoute != CallAudioRoute.BLUETOOTH -> setRoute(CallAudioRoute.WIRED)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (!started) return
            val removedBt = removedDevices.any { isBluetoothDevice(it) }
            val removedWired = removedDevices.any { isWiredDevice(it) }
            if (currentRoute == CallAudioRoute.BLUETOOTH && removedBt && !hasBluetooth()) {
                setRoute(preferredFallbackRoute())
            } else if (currentRoute == CallAudioRoute.WIRED && removedWired && !hasWiredHeadset()) {
                setRoute(preferredFallbackRoute())
            }
        }
    }

    fun getRoute(): CallAudioRoute = currentRoute

    fun hasBluetoothPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun isBluetoothDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && info.type == AudioDeviceInfo.TYPE_BLE_HEADSET)

    private fun isWiredDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
            info.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && info.type == AudioDeviceInfo.TYPE_USB_HEADSET)

    fun hasBluetooth(): Boolean {
        if (!hasBluetoothPermission()) return false
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.availableCommunicationDevices.any { isBluetoothDevice(it) }
            } else {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isBluetoothDevice(it) }
            }
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun hasWiredHeadset(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.availableCommunicationDevices.any { isWiredDevice(it) }
            } else {
                audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { isWiredDevice(it) }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun preferredFallbackRoute(): CallAudioRoute = when {
        hasBluetooth() -> CallAudioRoute.BLUETOOTH
        hasWiredHeadset() -> CallAudioRoute.WIRED
        else -> CallAudioRoute.EARPIECE
    }

    fun refreshPreferredRoute() {
        if (!started) return
        if (hasBluetooth() && currentRoute != CallAudioRoute.SPEAKER) {
            setRoute(CallAudioRoute.BLUETOOTH)
        } else if (hasWiredHeadset() && currentRoute == CallAudioRoute.EARPIECE) {
            setRoute(CallAudioRoute.WIRED)
        }
    }

    fun start() {
        if (started) return
        started = true
        previousMode = audioManager.mode
        @Suppress("DEPRECATION")
        previousSpeaker = audioManager.isSpeakerphoneOn

        requestAudioFocus()
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

        acquireCallWakeLocks()
        try {
            audioManager.registerAudioDeviceCallback(deviceCallback, mainHandler)
        } catch (_: Exception) {}

        // Priority: Bluetooth -> Wired jack/USB headset -> Earpiece
        setRoute(preferredFallbackRoute())
    }

    fun cycleRoute(): CallAudioRoute {
        val options = mutableListOf(CallAudioRoute.EARPIECE)
        if (hasWiredHeadset()) options.add(CallAudioRoute.WIRED)
        options.add(CallAudioRoute.SPEAKER)
        if (hasBluetooth()) options.add(CallAudioRoute.BLUETOOTH)

        val idx = options.indexOf(currentRoute)
        val next = if (idx >= 0) options[(idx + 1) % options.size] else preferredFallbackRoute()
        setRoute(next)
        return next
    }

    fun setRoute(route: CallAudioRoute) {
        currentRoute = route
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val devices = try {
                audioManager.availableCommunicationDevices
            } catch (_: SecurityException) {
                emptyList()
            }
            val target = when (route) {
                CallAudioRoute.BLUETOOTH -> if (hasBluetoothPermission()) {
                    devices.firstOrNull { isBluetoothDevice(it) }
                } else null
                CallAudioRoute.WIRED -> devices.firstOrNull { isWiredDevice(it) }
                CallAudioRoute.SPEAKER -> devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                }
                CallAudioRoute.EARPIECE -> devices.firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                }
            }
            try {
                if (target != null) {
                    audioManager.setCommunicationDevice(target)
                } else {
                    audioManager.clearCommunicationDevice()
                }
            } catch (_: SecurityException) {
                try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
            } catch (_: Exception) {}
        } else {
            @Suppress("DEPRECATION")
            try {
                when (route) {
                    CallAudioRoute.BLUETOOTH -> {
                        audioManager.isSpeakerphoneOn = false
                        audioManager.startBluetoothSco()
                        audioManager.isBluetoothScoOn = true
                    }
                    CallAudioRoute.WIRED -> {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                        audioManager.isSpeakerphoneOn = false
                    }
                    CallAudioRoute.SPEAKER -> {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                        audioManager.isSpeakerphoneOn = true
                    }
                    CallAudioRoute.EARPIECE -> {
                        audioManager.isBluetoothScoOn = false
                        audioManager.stopBluetoothSco()
                        audioManager.isSpeakerphoneOn = false
                    }
                }
            } catch (_: SecurityException) {
            } catch (_: Exception) {}
        }
        updateProximityLock()
        mainHandler.post { onRouteChanged(route) }
    }

    fun startRingingVibrate() {
        val vib = getVibrator() ?: return
        val pattern = longArrayOf(0, 260, 220, 260, 1200)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createWaveform(pattern, 0))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(pattern, 0)
            }
        } catch (_: Exception) {}
    }

    fun stopRingingVibrate() {
        try { getVibrator()?.cancel() } catch (_: Exception) {}
    }

    fun pulseShort() {
        val vib = getVibrator() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vib.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vib.vibrate(45)
            }
        } catch (_: Exception) {}
    }

    fun stop() {
        stopRingingVibrate()
        if (!started) return
        started = false
        try {
            audioManager.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Exception) {}
        releaseWakeLocks()
        abandonAudioFocus()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try { audioManager.clearCommunicationDevice() } catch (_: Exception) {}
        } else {
            @Suppress("DEPRECATION")
            try {
                audioManager.isBluetoothScoOn = false
                audioManager.stopBluetoothSco()
                audioManager.isSpeakerphoneOn = previousSpeaker
            } catch (_: Exception) {}
        }
        try { audioManager.mode = previousMode } catch (_: Exception) {}
    }

    private fun getVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

    private fun requestAudioFocus() {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(focusChangeListener)
            .build()
        focusRequest = req
        audioManager.requestAudioFocus(req)
    }

    private fun abandonAudioFocus() {
        focusRequest?.let {
            try { audioManager.abandonAudioFocusRequest(it) } catch (_: Exception) {}
        }
        focusRequest = null
    }

    private fun acquireCallWakeLocks() {
        try {
            if (cpuWakeLock == null) {
                cpuWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quickchat:call_cpu")
            }
            if (cpuWakeLock?.isHeld == false) cpuWakeLock?.acquire(60 * 60 * 1000L)
        } catch (_: Exception) {}

        try {
            if (wifiLock == null) {
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager.createWifiLock(mode, "quickchat:call_wifi")
            }
            if (wifiLock?.isHeld == false) wifiLock?.acquire()
        } catch (_: Exception) {}
    }

    private fun updateProximityLock() {
        if (currentRoute == CallAudioRoute.EARPIECE && started) {
            try {
                if (proximityWakeLock == null && powerManager.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK)) {
                    proximityWakeLock = powerManager.newWakeLock(
                        PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK,
                        "quickchat:call_prox"
                    )
                }
                if (proximityWakeLock?.isHeld == false) proximityWakeLock?.acquire(60 * 60 * 1000L)
            } catch (_: Exception) {}
        } else {
            try {
                if (proximityWakeLock?.isHeld == true) proximityWakeLock?.release()
            } catch (_: Exception) {}
        }
    }

    private fun releaseWakeLocks() {
        try { if (proximityWakeLock?.isHeld == true) proximityWakeLock?.release() } catch (_: Exception) {}
        try { if (cpuWakeLock?.isHeld == true) cpuWakeLock?.release() } catch (_: Exception) {}
        try { if (wifiLock?.isHeld == true) wifiLock?.release() } catch (_: Exception) {}
    }
}
