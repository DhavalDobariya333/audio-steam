package com.audiostream.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.session.MediaSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

@OptIn(UnstableApi::class)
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

        private val _activeSessionId = MutableStateFlow<String?>(null)
        val activeSessionId: StateFlow<String?> = _activeSessionId.asStateFlow()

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

    private var exoPlayer: ExoPlayer? = null
    private var mediaSession: MediaSession? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var currentUrl: String? = null
    private var currentSessionId: String? = null
    private var currentClientName: String? = null
    private var retryAttempts = 0
    private var isStopping = false
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        Log.i(TAG, "MonitorPlaybackService (Media3 ExoPlayer) initialized")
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
        isStopping = false
        currentUrl = url
        currentSessionId = sessionId
        currentClientName = clientName
        _activeSessionId.value = sessionId
        _currentSessionInfo.value = "$clientName ($sessionId)"

        acquireLocks()
        val notif = buildNotification("Connecting to live stream...", clientName)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notif, fgType)
        _playbackState.value = PlaybackStatus.CONNECTING

        try {
            val player = ensureExoPlayer()
            val dataSourceFactory = DefaultHttpDataSource.Factory()
                .setConnectTimeoutMs(10_000)
                .setReadTimeoutMs(15_000)
                .setAllowCrossProtocolRedirects(true)

            val mediaItem = MediaItem.Builder()
                .setUri(url)
                .setLiveConfiguration(
                    MediaItem.LiveConfiguration.Builder()
                        .setTargetOffsetMs(3_000L)
                        .setMinOffsetMs(1_500L)
                        .setMaxOffsetMs(10_000L)
                        .build()
                )
                .build()

            val hlsSource = HlsMediaSource.Factory(dataSourceFactory)
                .setAllowChunklessPreparation(false)
                .createMediaSource(mediaItem)

            player.setMediaSource(hlsSource)
            player.prepare()
            player.playWhenReady = true
            Log.i(TAG, "ExoPlayer preparing HLS live stream: $url")
        } catch (e: Exception) {
            Log.e(TAG, "Failed initializing ExoPlayer HLS playback: ${e.message}", e)
            _playbackState.value = PlaybackStatus.ERROR
            scheduleRetry()
        }
    }

    private fun ensureExoPlayer(): ExoPlayer {
        exoPlayer?.let { return it }

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                1_500, // minBufferMs
                8_000, // maxBufferMs
                500,   // bufferForPlaybackMs
                1_000  // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val audioAttributes = AudioAttributes.Builder()
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .setUsage(C.USAGE_MEDIA)
            .build()

        val player = ExoPlayer.Builder(this)
            .setLoadControl(loadControl)
            .setAudioAttributes(audioAttributes, true)
            .setWakeMode(C.WAKE_MODE_NETWORK)
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val clientName = currentClientName ?: "Target Phone"
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (!isStopping) {
                            _playbackState.value = PlaybackStatus.CONNECTING
                            updateNotification("Buffering live stream...", clientName)
                        }
                    }
                    Player.STATE_READY -> {
                        if (player.playWhenReady) {
                            retryAttempts = 0
                            _playbackState.value = PlaybackStatus.PLAYING
                            updateNotification("🟢 Live Listening Active (Media3 HLS)", clientName)
                        }
                    }
                    Player.STATE_ENDED -> {
                        // In live monitoring, HLS playlist can briefly empty during session rollover or reconnect
                        if (!isStopping && currentUrl != null) {
                            Log.i(TAG, "Live HLS playlist ended; polling for continuation in 3s...")
                            _playbackState.value = PlaybackStatus.CONNECTING
                            mainHandler.postDelayed({
                                if (!isStopping && currentUrl != null) {
                                    startPlayback(currentUrl!!, currentSessionId ?: "", clientName)
                                }
                            }, 3_000L)
                        }
                    }
                    Player.STATE_IDLE -> {
                        if (isStopping) {
                            _playbackState.value = PlaybackStatus.STOPPED
                        }
                    }
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                val clientName = currentClientName ?: "Target Phone"
                if (isPlaying && !isStopping) {
                    retryAttempts = 0
                    _playbackState.value = PlaybackStatus.PLAYING
                    updateNotification("🟢 Live Listening Active (Media3 HLS)", clientName)
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.e(TAG, "ExoPlayer error (${error.errorCodeName}): ${error.message}")
                if (!isStopping) {
                    _playbackState.value = PlaybackStatus.ERROR
                    scheduleRetry()
                }
            }
        })

        exoPlayer = player
        mediaSession?.release()
        mediaSession = MediaSession.Builder(this, player)
            .setId("monitor_live_session")
            .build()
        return player
    }

    private fun scheduleRetry() {
        val url = currentUrl ?: return
        val clientName = currentClientName ?: "Target Phone"
        retryAttempts++
        val shift = (retryAttempts - 1).coerceIn(0, 4)
        val backoffMs = minOf(2_000L shl shift, 30_000L)
        updateNotification("⚠️ Stream buffering — retrying in ${backoffMs / 1000}s...", clientName)
        mainHandler.postDelayed({
            if (!isStopping && currentUrl != null) {
                startPlayback(url, currentSessionId ?: "", clientName)
            }
        }, backoffMs)
    }

    private fun stopPlayback() {
        isStopping = true
        mainHandler.removeCallbacksAndMessages(null)
        retryAttempts = 0
        currentUrl = null
        currentSessionId = null
        _activeSessionId.value = null
        _currentSessionInfo.value = null

        try {
            mediaSession?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MediaSession: ${e.message}")
        } finally {
            mediaSession = null
        }

        try {
            exoPlayer?.stop()
            exoPlayer?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Error stopping ExoPlayer: ${e.message}")
        } finally {
            exoPlayer = null
        }

        releaseLocks()
        _playbackState.value = PlaybackStatus.STOPPED
    }

    private fun acquireLocks() {
        try {
            if (wakeLock?.isHeld != true) {
                val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AudioStreamMonitor:LiveLock").apply {
                    setReferenceCounted(false)
                    acquire(6 * 60 * 60 * 1000L)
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
