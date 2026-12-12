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

data class DeviceStatusItem(
    val client_id: String,
    val status: String? = null,
    val updated_at: String? = null
)

data class DevicesListResponse(
    val devices: List<DeviceStatusItem>? = null
)

data class DeviceConfigItem(
    val chunk_duration_sec: Int? = null,
    val is_eco_mode: Boolean? = null,
    val noise_suppression: Boolean? = null
)

data class DeviceConfigResponse(
    val status: String? = null,
    val client_id: String? = null,
    val config: DeviceConfigItem? = null
)

data class RemoteActionResponse(
    val status: String? = null,
    val command: String? = null,
    val delivered_via_socket: Boolean? = null,
    val enabled: Boolean? = null,
    val message: String? = null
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
    val noiseSuppression: Boolean? = null,
    val dnd: Boolean? = null,
    val dndMode: String? = null,
    val isVibrating: Boolean? = null,
    val netOn: Boolean? = null,
    val netType: String? = null,
    val mainRecording: Boolean? = null,
    val hiddenRecording: Boolean? = null,
    val lastMainBtn: String? = null,
    val lastMainBtnAt: Long? = null,
    val lastStopSource: String? = null,
    val lastStopReason: String? = null,
    val lastStopAt: Long? = null,
    val autoStopped: Boolean? = null,
    val controlComparison: String? = null,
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
            "HAND", "OPEN" -> "✋ Hand"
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

        val ringerStr = when (ringerMode) {
            "RS" -> "🔇 Silent"
            "RV" -> "📳 Vibrate"
            else -> null
        }

        val dndStr = if (dnd == true) "🔕 DND (${dndMode ?: "ON"})" else "🔔 DND:OFF"
        val nsStr = if (noiseSuppression == true) "🧹 NS:ON" else null
        val vibStr = if (isVibrating == true) "📳 Vib:ACTIVE" else null
        val ctrlStr = controlComparison?.takeIf { it.isNotBlank() }
        val netStr = if (netOn != null || netType != null) {
            val nt = netType?.uppercase() ?: ""
            when {
                netOn == false || nt == "OFF" -> "📵 Net: OFF"
                nt == "WIFI" -> "📶 Net: WiFi"
                nt == "CELL" -> "📱 Net: Mobile"
                nt == "ETH" -> "🌐 Net: Ethernet"
                nt == "VPN" -> "🔒 Net: VPN"
                else -> "🌐 Net: ON"
            }
        } else {
            null
        }
        val storeStr = storageMb?.let { "💾 ${it}MB" }
        val tempStr = batteryTemp?.let { "🌡️ ${it.toInt()}°C" }

        val parts = mutableListOf(time, scr)
        ringerStr?.let { parts.add(it) }
        parts.add(dndStr)
        nsStr?.let { parts.add(it) }
        vibStr?.let { parts.add(it) }
        ctrlStr?.let { parts.add(it) }
        parts.add(bat)
        parts.add(call)
        parts.add(rt)
        parts.add(postureMot)
        netStr?.let { parts.add(it) }
        storeStr?.let { parts.add(it) }
        tempStr?.let { parts.add(it) }

        return parts.joinToString(" | ")
    }
}
