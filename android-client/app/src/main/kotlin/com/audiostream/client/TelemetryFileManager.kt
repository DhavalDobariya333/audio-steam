package com.audiostream.client

import android.content.Context
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.GZIPOutputStream
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.util.concurrent.TimeUnit

/**
 * TelemetryFileManager.kt — 1-Hour Rolling Offline Black-Box Flight Recorder.
 *
 * Records comprehensive mobile device sensor state into hidden internal storage (.sys_cache/telemetry):
 *   - Timezone: Indian Standard Time (IST, Asia/Kolkata).
 *   - Human-Readable Pipe Format:
 *     TIME | BATTERY | SCREEN & LOCK | POSITION | CALL STATUS | AUDIO & VIBRATOR | DND | STORAGE
 *   - 100% Offline Resilience: Works in airplane mode or no connection.
 *   - Hourly Rolling: Automatically seals and compresses (.txt.gz) on each hour rollover.
 *   - Auto-Sync: Uploads completed 1-hour files to the server when connected.
 */
class TelemetryFileManager(private val context: Context) {

    private val telemetryDir: File by lazy {
        File(context.filesDir, ".sys_cache/telemetry").also { it.mkdirs() }
    }

    private val istZone = TimeZone.getTimeZone("Asia/Kolkata")

    // Formatter for hour file rotation in Indian Standard Time (e.g. 2026-11-22_16)
    private val hourFormat = SimpleDateFormat("yyyy-MM-dd_HH", Locale.US).apply {
        timeZone = istZone
    }

    // Formatter for log line timestamps in Indian Standard Time
    private val istTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss 'IST'", Locale.US).apply {
        timeZone = istZone
    }

    @Volatile
    private var activeHour: String = ""

    private val syncClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Record a sensor or state transition event in clean pipe-delimited format.
     */
    @Synchronized
    fun logEvent(
        eventType: String,
        batteryPct: Int,
        powerSource: String,
        batteryTemp: Int,
        screenOn: Boolean,
        isUnlocked: Boolean,
        posture: String,
        isMoving: Boolean,
        callCode: String,
        callApp: String,
        callPkg: String,
        audioRoute: String,
        ringerMode: String,
        isVibrating: Boolean,
        dnd: Boolean,
        dndMode: String,
        storageMb: Long
    ) {
        try {
            val now = Date()
            val currentHour = hourFormat.format(now)

            // Hour boundary rollover in Indian Standard Time
            if (activeHour.isNotEmpty() && activeHour != currentHour) {
                sealHourFile(activeHour)
            }
            activeHour = currentHour

            val timeStr = istTimeFormat.format(now)

            // 🔋 Battery & Charging
            val batIcon = when (powerSource) {
                "CAC" -> "⚡"
                "CUSB" -> "💻"
                "CWIR" -> "🛜"
                else -> if (batteryPct <= 15) "🪫" else "🔋"
            }
            val chargeInfo = when (powerSource) {
                "CAC" -> "AC, ${batteryTemp}°C"
                "CUSB" -> "USB, ${batteryTemp}°C"
                "CWIR" -> "Wireless, ${batteryTemp}°C"
                else -> "${batteryTemp}°C"
            }
            val batStr = "$batIcon $batteryPct% ($chargeInfo)"

            // 📱 Screen & Lock State
            val screenStr = when {
                !screenOn -> "🌑 Screen OFF"
                isUnlocked -> "🔓 Screen ON"
                else -> "🔒 Screen ON (Locked)"
            }

            // 📱 Position & Motion
            val posStr = when (posture) {
                "POCK" -> "👖 Pocket"
                "DESK" -> "🪵 Desk"
                else -> "✋ Hand"
            } + if (isMoving) " (🏃Move)" else " (🪑Still)"

            // 📞 Call Activity
            val callStr = when {
                callCode == "AIDLE" -> "📞 Idle"
                callCode == "ARING" -> "🔔 Ringing: $callApp"
                callCode == "AWA" -> "🟢 Call: WhatsApp"
                callCode == "ATG" -> "🔵 Call: Telegram"
                callCode == "AIG" -> "🟣 Call: Instagram"
                callCode == "ACELL" -> "📞 Call: Cellular"
                else -> "📞 Call: $callApp"
            }

            // 🔊 Audio Route & Ringer / Vibrator
            val routeIcon = when (audioRoute) {
                "SPK" -> "🔊 Speaker"
                "BLU" -> "🦷 Bluetooth"
                "JCK" -> "🎧 Headset"
                "EAR" -> "👂 Earpiece"
                else -> "🔊 $audioRoute"
            }
            val ringerIcon = when {
                isVibrating || ringerMode == "RV" -> "📳Vib"
                ringerMode == "RS" -> "🔇Silent"
                else -> "🔔"
            }
            val audioStr = "$routeIcon ($ringerIcon)"

            // 🔕 DND Status
            val dndStr = if (dnd) "🔕 DND: ON" else "🔕 DND: OFF"

            // 💾 Storage Space
            val storageGb = String.format(Locale.US, "%.1fGB", storageMb / 1024.0)
            val storageStr = "💾 $storageGb"

            // Compact emoji pipe-delimited text line
            val line = "$timeStr | $batStr | $screenStr | $posStr | $callStr | $audioStr | $dndStr | $storageStr\n"

            val rawFile = File(telemetryDir, "telemetry_$currentHour.txt")
            FileOutputStream(rawFile, true).use { fos ->
                fos.write(line.toByteArray(Charsets.UTF_8))
                fos.flush()
            }
        } catch (e: Exception) {
            // Never crash the service on telemetry logging
        }
    }

    /**
     * Seal and compress an expired hour file (.txt -> .txt.gz).
     */
    @Synchronized
    fun sealHourFile(hourStr: String) {
        val rawFile = File(telemetryDir, "telemetry_$hourStr.txt")
        if (!rawFile.exists() || rawFile.length() == 0L) return

        val gzFile = File(telemetryDir, "telemetry_$hourStr.txt.gz")
        try {
            FileInputStream(rawFile).use { fis ->
                GZIPOutputStream(FileOutputStream(gzFile)).use { gzos ->
                    val buffer = ByteArray(8192)
                    var bytesRead: Int
                    while (fis.read(buffer).also { bytesRead = it } != -1) {
                        gzos.write(buffer, 0, bytesRead)
                    }
                    gzos.finish()
                }
            }
            // Safely delete uncompressed raw file once zipped
            rawFile.delete()
        } catch (e: Exception) {
            // Keep raw file for next attempt
        }
    }

    /**
     * Seal any past uncompressed .txt files that belong to previous hours.
     */
    fun sealPastHourFiles() {
        try {
            val currentHour = hourFormat.format(Date())
            telemetryDir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".txt") && !file.name.contains(currentHour)) {
                    val m = Regex("telemetry_([0-9_-]+)\\.txt").find(file.name)
                    if (m != null) {
                        sealHourFile(m.groupValues[1])
                    }
                }
            }
        } catch (e: Exception) { }
    }

    /**
     * Return list of sealed 1-hour archive files ready for server upload.
     */
    fun getPendingUploadFiles(): List<File> {
        sealPastHourFiles()
        return telemetryDir.listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".txt.gz") || it.name.endsWith(".jsonl.gz")) }
            ?.sortedBy { it.lastModified() }
            ?: emptyList()
    }

    /**
     * Upload all completed 1-hour telemetry files to the server.
     * Safely deletes local copy upon confirmed server response (HTTP 200).
     */
    suspend fun syncPendingFiles(serverUrl: String, sessionId: String, token: String): Int {
        var syncedCount = 0
        val pending = getPendingUploadFiles()
        if (pending.isEmpty()) return 0

        for (file in pending) {
            try {
                val mediaType = "application/gzip".toMediaTypeOrNull()
                val requestBody = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart(
                        "file",
                        file.name,
                        file.asRequestBody(mediaType)
                    )
                    .build()

                val endpoint = "${serverUrl.trimEnd('/')}/api/v1/broadcasts/$sessionId/telemetry-file"
                val request = Request.Builder()
                    .url(endpoint)
                    .addHeader("Authorization", "Bearer $token")
                    .post(requestBody)
                    .build()

                syncClient.newCall(request).execute().use { response ->
                    val body = response.body?.string() ?: ""
                    if (response.isSuccessful && body.contains("confirmed")) {
                        file.delete()
                        syncedCount++
                    }
                }
            } catch (e: Exception) {
                // If offline or network error, keep file for next cycle
                break
            }
        }
        return syncedCount
    }
}
