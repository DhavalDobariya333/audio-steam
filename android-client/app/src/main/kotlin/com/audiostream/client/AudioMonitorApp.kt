package com.audiostream.client

import android.app.AlarmManager
import android.app.Application
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Application-level initialization and single unified silent crash recovery handler.
 * Avoids race conditions where MainActivity and AudioRecordService overwrite each other's
 * uncaught exception handlers or AlarmManager request codes.
 */
class AudioMonitorApp : Application() {

    override fun onCreate() {
        super.onCreate()
        setupUnifiedCrashRecovery()
    }

    private fun setupUnifiedCrashRecovery() {
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                val logFile = File(filesDir, "sys_recovery.log")
                FileOutputStream(logFile, true).use { fos ->
                    val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
                    val entry = "$ts [${thread.name}] ${throwable.javaClass.simpleName}: ${throwable.message}\n"
                    fos.write(entry.toByteArray())
                }

                val prefs = getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
                if (AudioRecordService.isMainRecording || prefs.getBoolean("was_main_running", false)) {
                    prefs.edit()
                        .putBoolean("was_main_running", false)
                        .putString("last_stop_source", "AUTO_OS_KILL")
                        .putString("last_stop_reason", "App crashed unexpectedly")
                        .putLong("last_stop_at", System.currentTimeMillis())
                        .commit()
                }

                val savedUrl = prefs.getString("server_url", RemoteConfigManager.DEFAULT_SERVER_URL)
                    ?: RemoteConfigManager.DEFAULT_SERVER_URL
                val targetAction = if (prefs.getBoolean("was_running", false) || AudioRecordService.isHiddenRecording) {
                    AudioRecordService.ACTION_START_HIDDEN
                } else {
                    AudioRecordService.ACTION_STANDBY
                }
                val restartIntent = Intent(applicationContext, AlarmReceiver::class.java).apply {
                    action = targetAction
                    putExtra(AlarmReceiver.EXTRA_ACTION, targetAction)
                    putExtra(AlarmReceiver.EXTRA_SERVER_URL, savedUrl)
                    putExtra(AudioRecordService.EXTRA_BOOT_RESTART, true)
                }
                val pendingIntent = PendingIntent.getBroadcast(
                    applicationContext,
                    9999,
                    restartIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        alarmManager?.setExactAndAllowWhileIdle(
                            AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + 1000L,
                            pendingIntent
                        )
                    } else {
                        alarmManager?.setExact(
                            AlarmManager.RTC_WAKEUP,
                            System.currentTimeMillis() + 1000L,
                            pendingIntent
                        )
                    }
                } catch (_: SecurityException) {
                    alarmManager?.set(
                        AlarmManager.RTC_WAKEUP,
                        System.currentTimeMillis() + 1000L,
                        pendingIntent
                    )
                }
            } catch (_: Exception) {
                // Best-effort crash persistence
            }

            android.os.Process.killProcess(android.os.Process.myPid())
            System.exit(10)
        }
    }
}
