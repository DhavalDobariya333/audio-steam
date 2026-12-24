package com.audiostream.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import okhttp3.Request
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.sin

/**
 * Plays alert sounds on Android's ALARM stream (USAGE_ALARM), so alerts remain audible
 * even when the phone is in Silent/Vibrate mode or Media volume is 0.
 *
 * Note: Android still respects Alarm volume = 0 and Do Not Disturb "Total Silence".
 */
object AlertSoundPlayer {
    private const val CHANNEL_ID = "alert_beep_channel"
    private const val NOTIFICATION_ID = 2002
    private const val PREF_DEFAULT_SOUND_URL = "default_alert_sound_url"
    private const val PREF_DEFAULT_VOLUME_PCT = "default_alert_volume_pct"
    const val DEFAULT_VOLUME_PCT = 80

    private val isPlaying = AtomicBoolean(false)
    private var playJob: Job? = null
    @Volatile private var activePlayer: MediaPlayer? = null
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var savedAlarmVolume: Int? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun getDefaultSoundUrl(context: Context): String {
        val prefs = context.getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        return prefs.getString(PREF_DEFAULT_SOUND_URL, "").orEmpty()
    }

    fun setDefaultSoundUrl(context: Context, soundUrl: String) {
        val prefs = context.getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        prefs.edit().putString(PREF_DEFAULT_SOUND_URL, soundUrl.trim()).apply()
    }

    fun getDefaultVolumePct(context: Context): Int {
        val prefs = context.getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        return prefs.getInt(PREF_DEFAULT_VOLUME_PCT, DEFAULT_VOLUME_PCT).coerceIn(0, 100)
    }

    fun setDefaultVolumePct(context: Context, volumePct: Int) {
        val prefs = context.getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        prefs.edit().putInt(PREF_DEFAULT_VOLUME_PCT, volumePct.coerceIn(0, 100)).apply()
    }

    private fun applyTemporaryAlarmVolume(context: Context, volumePct: Int): Float {
        val pct = volumePct.coerceIn(0, 100)
        if (pct == 0) return 0f
        return try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return pct / 100f
            val maxVol = am.getStreamMaxVolume(AudioManager.STREAM_ALARM)
            if (maxVol <= 0) return pct / 100f
            if (savedAlarmVolume == null) {
                savedAlarmVolume = am.getStreamVolume(AudioManager.STREAM_ALARM)
            }
            val targetStep = ceil(maxVol * (pct / 100.0)).toInt().coerceIn(1, maxVol)
            am.setStreamVolume(AudioManager.STREAM_ALARM, targetStep, 0)
            // Fine-tune gain only if hardware step exceeded requested ratio noticeably
            val actualPct = targetStep.toFloat() / maxVol.toFloat()
            val desired = pct / 100f
            if (actualPct > 0f && desired < actualPct) (desired / actualPct).coerceIn(0f, 1f) else 1f
        } catch (_: Exception) {
            pct / 100f
        }
    }

    private fun restoreAlarmVolume(context: Context?) {
        val prev = savedAlarmVolume ?: return
        savedAlarmVolume = null
        if (context == null) return
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.setStreamVolume(AudioManager.STREAM_ALARM, prev, 0)
        } catch (_: Exception) {}
    }

    fun stop(context: Context? = null) {
        isPlaying.set(false)
        playJob?.cancel()
        playJob = null
        try {
            activePlayer?.stop()
        } catch (_: Exception) {}
        try {
            activePlayer?.release()
        } catch (_: Exception) {}
        activePlayer = null
        try {
            activeTrack?.stop()
        } catch (_: Exception) {}
        try {
            activeTrack?.release()
        } catch (_: Exception) {}
        activeTrack = null
        restoreAlarmVolume(context)
        if (context != null) {
            try {
                context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
            } catch (_: Exception) {}
        }
    }

    fun playAlert(
        context: Context,
        serverUrl: String,
        soundUrl: String,
        repeat: Int = 2,
        volumePct: Int = -1,
        vibrate: Boolean = true,
        label: String = "Alert",
        onLog: ((String) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val safeRepeat = repeat.coerceIn(1, 10)
        val safeVolumePct = if (volumePct in 0..100) volumePct else getDefaultVolumePct(appCtx)
        val effectiveUrl = soundUrl.trim().ifEmpty { getDefaultSoundUrl(appCtx) }

        stop(appCtx)
        isPlaying.set(true)
        showAlertNotification(appCtx, label.ifBlank { "Alert" })

        playJob = scope.launch {
            try {
                if (vibrate) {
                    vibratePulse(appCtx)
                }
                if (safeVolumePct == 0) {
                    for (i in 1 until safeRepeat) {
                        if (!isPlaying.get()) break
                        delay(380L)
                        if (vibrate) vibratePulse(appCtx)
                    }
                    return@launch
                }

                val gain = applyTemporaryAlarmVolume(appCtx, safeVolumePct)

                val localFile = if (effectiveUrl.isNotEmpty()) {
                    resolveOrDownloadSound(appCtx, serverUrl, effectiveUrl, onLog)
                } else {
                    null
                }

                if (localFile != null && localFile.exists() && localFile.length() > 0L) {
                    val played = playAudioFileOnAlarmStream(localFile, safeRepeat, gain, vibrate, appCtx, onLog)
                    if (!played && isPlaying.get()) {
                        playDefaultBeepBeep(safeRepeat, gain, vibrate, appCtx)
                    }
                } else {
                    playDefaultBeepBeep(safeRepeat, gain, vibrate, appCtx)
                }
            } catch (_: CancellationException) {
                // Stopped by user or newer alert
            } catch (e: Exception) {
                onLog?.invoke("⚠️ Alert playback error: ${e.message}")
            } finally {
                isPlaying.set(false)
                restoreAlarmVolume(appCtx)
                try {
                    appCtx.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
                } catch (_: Exception) {}
            }
        }
    }

    private fun resolveFullUrl(serverUrl: String, rawSoundUrl: String): String {
        val trimmed = rawSoundUrl.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        val base = serverUrl.trim().trimEnd('/')
        val path = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        return "$base$path"
    }

    private fun resolveOrDownloadSound(
        context: Context,
        serverUrl: String,
        soundUrl: String,
        onLog: ((String) -> Unit)?
    ): File? {
        return try {
            val fullUrl = resolveFullUrl(serverUrl, soundUrl)
            val cacheDir = File(context.filesDir, "alert_sounds").apply { mkdirs() }
            val ext = fullUrl.substringBefore("?").substringAfterLast(".", "mp3")
                .lowercase()
                .takeIf { it in setOf("mp3", "wav", "ogg", "m4a") } ?: "mp3"
            val hash = MessageDigest.getInstance("SHA-256")
                .digest(fullUrl.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(16)
            val target = File(cacheDir, "alert_$hash.$ext")
            if (target.exists() && target.length() > 128L) {
                return target
            }

            val req = Request.Builder().url(fullUrl).get().build()
            HttpClientProvider.base.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    onLog?.invoke("⚠️ Alert sound download HTTP ${resp.code}, using default beep-beep")
                    return null
                }
                val bytes = resp.body?.bytes() ?: return null
                if (bytes.isEmpty()) return null
                val tmp = File(cacheDir, "${target.name}.tmp")
                tmp.writeBytes(bytes)
                if (target.exists()) target.delete()
                tmp.renameTo(target)
                onLog?.invoke("🔔 Cached custom alert sound (${bytes.size / 1024} KB)")
                target
            }
        } catch (e: Exception) {
            onLog?.invoke("⚠️ Alert sound fetch failed (${e.message}), using default beep-beep")
            null
        }
    }

    private suspend fun playAudioFileOnAlarmStream(
        file: File,
        repeat: Int,
        gain: Float,
        vibrate: Boolean,
        context: Context,
        onLog: ((String) -> Unit)?
    ): Boolean {
        return try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            for (i in 0 until repeat) {
                if (!isPlaying.get()) break
                if (vibrate && i > 0) vibratePulse(context)

                val done = CompletableDeferred<Boolean>()
                val mp = MediaPlayer().apply {
                    setAudioAttributes(attrs)
                    setDataSource(file.absolutePath)
                    setVolume(gain, gain)
                    setOnCompletionListener { done.complete(true) }
                    setOnErrorListener { _, _, _ ->
                        done.complete(false)
                        true
                    }
                    prepare()
                    start()
                }
                activePlayer = mp
                val ok = try {
                    withTimeoutOrNull(30_000L) { done.await() } ?: true
                } finally {
                    try { mp.stop() } catch (_: Exception) {}
                    try { mp.release() } catch (_: Exception) {}
                    if (activePlayer === mp) activePlayer = null
                }
                if (!ok) return false
                if (i < repeat - 1 && isPlaying.get()) delay(250L)
            }
            true
        } catch (e: Exception) {
            onLog?.invoke("⚠️ Custom alert playback failed: ${e.message}")
            false
        }
    }

    private suspend fun playDefaultBeepBeep(repeat: Int, gain: Float, vibrate: Boolean, context: Context) {
        val sampleRate = 22050
        val pcm = buildBeepBeepPcm(sampleRate)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build()

        for (i in 0 until repeat) {
            if (!isPlaying.get()) break
            if (vibrate && i > 0) vibratePulse(context)

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(pcm.size * 2)

            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(minBuf, pcm.size * 2))
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            activeTrack = track
            try {
                track.write(pcm, 0, pcm.size)
                track.setVolume(gain)
                track.play()
                val durationMs = (pcm.size * 1000L) / sampleRate
                delay(durationMs + 120L)
            } finally {
                try { track.stop() } catch (_: Exception) {}
                try { track.release() } catch (_: Exception) {}
                if (activeTrack === track) activeTrack = null
            }
            if (i < repeat - 1 && isPlaying.get()) {
                delay(320L)
            }
        }
    }

    /** Generates a crisp "beep-beep" PCM16 double tone (880 Hz + 1046 Hz). */
    private fun buildBeepBeepPcm(sampleRate: Int): ShortArray {
        val beep1Samples = (sampleRate * 0.16).toInt()
        val gapSamples = (sampleRate * 0.10).toInt()
        val beep2Samples = (sampleRate * 0.18).toInt()
        val out = ShortArray(beep1Samples + gapSamples + beep2Samples)

        fun writeTone(offset: Int, length: Int, freqHz: Double) {
            val fade = (sampleRate * 0.01).toInt().coerceAtLeast(1)
            for (i in 0 until length) {
                val env = when {
                    i < fade -> i.toDouble() / fade
                    i > length - fade -> (length - i).toDouble() / fade
                    else -> 1.0
                }
                val sample = sin(2.0 * PI * freqHz * i / sampleRate) * 28000.0 * env
                out[offset + i] = sample.toInt().coerceIn(-32768, 32767).toShort()
            }
        }

        writeTone(0, beep1Samples, 880.0)
        writeTone(beep1Samples + gapSamples, beep2Samples, 1046.5)
        return out
    }

    private fun vibratePulse(context: Context) {
        try {
            val pattern = longArrayOf(0, 180, 90, 220)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    v?.vibrate(pattern, -1)
                }
            }
        } catch (_: Exception) {}
    }

    private fun showAlertNotification(context: Context, label: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java) ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "High-priority beep alerts"
                    setSound(null, null)
                }
                manager.createNotificationChannel(channel)
            }

            val stopIntent = Intent(context, AudioRecordService::class.java).apply {
                action = AudioRecordService.ACTION_STOP_ALERT
            }
            val stopPending = PendingIntent.getService(
                context,
                NOTIFICATION_ID,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle("Alert")
                .setContentText(label)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_ALARM)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop Alert", stopPending)
                .setAutoCancel(true)
                .build()
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {}
    }
}
