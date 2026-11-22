package com.audiostream.monitor

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class SessionItem(
    val session_id: String,
    val client_id: String? = null,
    val client_name: String? = null,
    val device_info: String? = null,
    val status: String? = null,
    val stream_type: String? = null,
    val started_at: String? = null
)

data class ActiveSessionsResponse(
    val sessions: List<SessionItem>? = null
)

data class ArchiveFileItem(
    val name: String,
    val size: Long = 0,
    val modified: String? = null
)

data class ArchiveFilesResponse(
    val files: List<ArchiveFileItem>? = null
)

data class TelemetryEvent(
    val type: String,
    val clientId: String? = null,
    val battery: Int? = null,
    val storageMb: Long? = null,
    val route: String? = null,
    val screenOn: Boolean? = null,
    val isUnlocked: Boolean? = null,
    val powerSource: String? = null,
    val ringerMode: String? = null,
    val isSpeech: Boolean? = null,
    val audioDb: Double? = null,
    val batteryTemp: Double? = null,
    val isMoving: Boolean? = null,
    val posture: String? = null,
    val callApp: String? = null,
    val callPkg: String? = null,
    val callCode: String? = null,
    val ecoMode: Boolean? = null,
    val dnd: Boolean? = null,
    val dndMode: String? = null,
    val isVibrating: Boolean? = null,
    val timestamp: String? = null,
    val timestamp_ist: String? = null
) {
    fun toPureTelemetryLine(): String {
        val time = timestamp_ist ?: SimpleDateFormat("HH:mm:ss 'IST'", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("Asia/Kolkata")
        }.format(Date())

        val pwr = when (powerSource) {
            "CAC" -> "⚡AC"
            "CUSB" -> "💻USB"
            "CWIR" -> "🛜Wireless"
            else -> "🔋Bat"
        }
        val bat = battery?.let { "🔋 $it% ($pwr)" } ?: "🔋 --%"

        val scr = when {
            screenOn == true && isUnlocked == true -> "📱 Screen: ON (Unlocked)"
            screenOn == true -> "📱 Screen: ON (Locked)"
            screenOn == false -> "🌑 Screen: OFF"
            else -> "📱 Screen: --"
        }

        val post = when (posture) {
            "POCK" -> "👖 Pocket"
            "DESK" -> "🪵 Desk"
            "HAND" -> "✋ Hand"
            else -> "✋ --"
        }
        val mot = if (isMoving == true) " (🏃 Moving)" else " (🪑 Still)"
        val postureMot = "$post$mot"

        val call = when {
            callCode == "AWA" -> "📞 WhatsApp (In-Call)"
            callCode == "AIG" -> "📞 Instagram (In-Call)"
            callCode == "ATG" -> "📞 Telegram (In-Call)"
            callCode == "ACELL" -> "📞 Cellular (In-Call)"
            callCode == "AZOOM" -> "💻 Zoom (In-Call)"
            callCode == "AMEET" -> "📹 Meet (In-Call)"
            callCode != null && callCode != "AIDLE" -> "📞 ${callApp ?: callCode} (In-Call)"
            else -> "📞 Call: Idle"
        }

        val rt = when (route) {
            "SPK" -> "🔊 SPK"
            "JCK" -> "🎧 JCK"
            "BLU" -> "📡 BLU"
            else -> "🔊 ${route ?: "--"}"
        }

        val dndStr = if (dnd == true) "🔕 DND (${dndMode ?: "ON"})" else "🔔 DND:OFF"
        val vibStr = if (isVibrating == true) " | 📳 Vib:ACTIVE" else ""
        val tempStr = batteryTemp?.let { " | 🌡️ ${it.toInt()}°C" } ?: ""
        val storeStr = storageMb?.let { " | 💾 ${it}MB" } ?: ""

        return "$time | $bat | $scr | $postureMot | $call | $rt | $dndStr$vibStr$tempStr$storeStr"
    }
}
