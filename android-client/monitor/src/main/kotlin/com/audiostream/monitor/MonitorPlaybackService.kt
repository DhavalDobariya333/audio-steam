package com.audiostream.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

class MonitorPlaybackService : Service() {

    companion object {
        private const val TAG = "MonitorPlaybackService"
        private const val CHANNEL_ID = "monitor_live_audio_playback"
        private const val NOTIFICATION_ID = 4040

        const val ACTION_START = "com.audiostream.monitor.action.START_PLAYBACK"
        const val ACTION_STOP = "com.audiostream.monitor.action.STOP_PLAYBACK"
        const val EXTRA_STREAM_URL = "extra_stream_url"
        const val EXTRA_SESSION_ID = "extra_session_id"
        const val EXTRA_CLIENT_NAME = "extra_client_name"

        enum class PlaybackStatus {
            IDLE,
            CONNECTING,
            PLAYING,
            STOPPED,
            ERROR
        }

        private val _playbackState = MutableStateFlow(PlaybackStatus.IDLE)
        val playbackState: StateFlow<PlaybackStatus> = _playbackState.asStateFlow()

        private val _currentSessionInfo = MutableStateFlow<String?>(null)
        val currentSessionInfo: StateFlow<String?> = _currentSessionInfo.asStateFlow()

        fun startListening(context: Context, streamUrl: String, sessionId: String, clientName: String?) {
            val intent = Intent(context, MonitorPlaybackService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_STREAM_URL, streamUrl)
                putExtra(EXTRA_SESSION_ID, sessionId)
                putExtra(EXTRA_CLIENT_NAME, clientName)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopListening(context: Context) {
            val intent = Intent(context, MonitorPlaybackService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var currentUrl: String? = null
    private var currentSessionId: String? = null
    private var currentClientName: String? = null
    private var retryAttempts = 0
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        Log.i(TAG, "MonitorPlaybackService initialized")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        when (action) {
            ACTION_START -> {
                val url = intent.getStringExtra(EXTRA_STREAM_URL) ?: return START_NOT_STICKY
                val sessionId = intent.getStringExtra(EXTRA_SESSION_ID) ?: "active"
                val clientName = intent.getStringExtra(EXTRA_CLIENT_NAME) ?: "Target Phone"
                startPlayback(url, sessionId, clientName)
            }
            ACTION_STOP -> {
                stopPlayback()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_STICKY
    }

    private fun startPlayback(url: String, sessionId: String, clientName: String) {
        mainHandler.removeCallbacksAndMessages(null)
        currentUrl = url
        currentSessionId = sessionId
        currentClientName = clientName
        _currentSessionInfo.value = "$clientName ($sessionId)"

        acquireLocks()
        startForeground(NOTIFICATION_ID, buildNotification("Connecting to live stream...", clientName))
        _playbackState.value = PlaybackStatus.CONNECTING

        try {
            mediaPlayer?.release()
            mediaPlayer = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setWakeMode(applicationContext, PowerManager.PARTIAL_WAKE_LOCK)
                setDataSource(url)

                setOnPreparedListener { mp ->
                    retryAttempts = 0
                    Log.i(TAG, "MediaPlayer prepared, starting audio output")
                    mp.start()
                    _playbackState.value = PlaybackStatus.PLAYING
                    updateNotification("🟢 Live Listening Active (Lock Screen Safe)", clientName)
                }

                setOnInfoListener { _, what, _ ->
                    if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                        _playbackState.value = PlaybackStatus.CONNECTING
                    } else if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                        _playbackState.value = PlaybackStatus.PLAYING
                    }
                    true
                }

                setOnErrorListener { _, what, extra ->
                    Log.e(TAG, "MediaPlayer error: what=$what, extra=$extra")
                    _playbackState.value = PlaybackStatus.ERROR
                    retryAttempts++
                    val shift = (retryAttempts - 1).coerceIn(0, 5)
                    val backoffMs = minOf(2_500L shl shift, 60_000L)
                    updateNotification("⚠️ Stream error — retrying in ${backoffMs / 1000}s...", clientName)
                    mainHandler.postDelayed({
                        if (_playbackState.value == PlaybackStatus.ERROR && currentUrl != null) {
                            startPlayback(currentUrl!!, currentSessionId ?: "", currentClientName ?: "")
                        }
                    }, backoffMs)
                    true
                }

                setOnCompletionListener {
                    Log.i(TAG, "Playback completed / stream ended")
                    _playbackState.value = PlaybackStatus.STOPPED
                    releaseLocks()
                }

                prepareAsync()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed initializing live audio playback: ${e.message}", e)
            _playbackState.value = PlaybackStatus.ERROR
            releaseLocks()
            updateNotification("Error opening stream: ${e.localizedMessage}", clientName)
        }
    }

    private fun stopPlayback() {
        mainHandler.removeCallbacksAndMessages(null)
        retryAttempts = 0
        try {
            mediaPlayer?.stop()
            mediaPlayer?.reset()
            mediaPlayer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping player: ${e.message}")
        } finally {
            mediaPlayer = null
        }
        releaseLocks()
        _playbackState.value = PlaybackStatus.STOPPED
        _currentSessionInfo.value = null
    }

    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioStreamMonitor:LiveLock").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L) // 6-hour safety cap while actively playing
                }
            }

            if (wifiLock?.isHeld != true) {
                val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val wifiMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wifiManager.createWifiLock(wifiMode, "AudioStreamMonitor:WifiLock").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed acquiring wakelock/wifilock: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing locks: ${e.message}")
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Live Audio Playback",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps stealth audio streaming active in background"
                setShowBadge(false)
            }
            val manager = getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(statusText: String, clientName: String): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(this, MonitorPlaybackService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPendingIntent = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("📡 $clientName — Live Audio")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.stat_sys_speakerphone)
            .setOngoing(true)
            .setContentIntent(contentPendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "Stop Listening", stopPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun updateNotification(statusText: String, clientName: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        manager?.notify(NOTIFICATION_ID, buildNotification(statusText, clientName))
    }

    override fun onDestroy() {
        super.onDestroy()
        stopPlayback()
        releaseLocks()
        Log.i(TAG, "MonitorPlaybackService destroyed")
    }
}
