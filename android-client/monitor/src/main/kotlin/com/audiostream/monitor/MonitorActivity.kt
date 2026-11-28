package com.audiostream.monitor

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

class MonitorActivity : AppCompatActivity(), MonitorSocketManager.SocketEventListener {

    companion object {
        private const val PREFS_NAME = "stealth_monitor_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val DEFAULT_SERVER_URL = "http://10.0.2.2:8765"
        private const val MAX_LOG_LINES = 300
    }

    private lateinit var prefs: SharedPreferences
    private val socketManager = MonitorSocketManager()
    private val apiClient = MonitorApiClient()
    private val mainHandler = Handler(Looper.getMainLooper())

    // UI elements
    private lateinit var tvConnectionStatus: TextView
    private lateinit var tvDeviceHeader: TextView
    private lateinit var tvSessionMeta: TextView
    private lateinit var etServerUrl: EditText
    private lateinit var btnConnect: Button
    private lateinit var tvPlayerState: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var cardCallBanner: LinearLayout
    private lateinit var tvCallIcon: TextView
    private lateinit var tvCallTitle: TextView
    private lateinit var tvCallSubtitle: TextView

    // HUD items
    private lateinit var tvHudBattery: TextView
    private lateinit var tvHudScreen: TextView
    private lateinit var tvHudPosture: TextView
    private lateinit var tvHudCall: TextView
    private lateinit var tvHudAudio: TextView
    private lateinit var tvHudDnd: TextView
    private lateinit var tvHudStorage: TextView
    private lateinit var tvHudTime: TextView
    private lateinit var tvHudMainBtn: TextView
    private lateinit var tvHudStopCompare: TextView

    // Pure Telemetry Feed
    private lateinit var scrollTelemetry: ScrollView
    private lateinit var tvTelemetryLog: TextView
    private lateinit var btnDownloadArchives: TextView

    private val telemetryFeedLines = ArrayList<String>()
    private var activeSessionId: String? = null
    private var activeClientName: String? = null
    private var activeClientId: String? = null
    private var lastSessionPollMs: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        initViews()
        setupListeners()
        observePlaybackState()
        requestNotificationPermission()

        val savedUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        etServerUrl.setText(savedUrl)

        connectToTarget(savedUrl)
    }

    private fun initViews() {
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        tvDeviceHeader = findViewById(R.id.tvDeviceHeader)
        tvSessionMeta = findViewById(R.id.tvSessionMeta)
        etServerUrl = findViewById(R.id.etServerUrl)
        btnConnect = findViewById(R.id.btnConnect)
        tvPlayerState = findViewById(R.id.tvPlayerState)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        cardCallBanner = findViewById(R.id.cardCallBanner)
        tvCallIcon = findViewById(R.id.tvCallIcon)
        tvCallTitle = findViewById(R.id.tvCallTitle)
        tvCallSubtitle = findViewById(R.id.tvCallSubtitle)

        tvHudBattery = findViewById(R.id.tvHudBattery)
        tvHudScreen = findViewById(R.id.tvHudScreen)
        tvHudPosture = findViewById(R.id.tvHudPosture)
        tvHudCall = findViewById(R.id.tvHudCall)
        tvHudAudio = findViewById(R.id.tvHudAudio)
        tvHudDnd = findViewById(R.id.tvHudDnd)
        tvHudStorage = findViewById(R.id.tvHudStorage)
        tvHudTime = findViewById(R.id.tvHudTime)
        tvHudMainBtn = findViewById(R.id.tvHudMainBtn)
        tvHudStopCompare = findViewById(R.id.tvHudStopCompare)

        scrollTelemetry = findViewById(R.id.scrollTelemetry)
        tvTelemetryLog = findViewById(R.id.tvTelemetryLog)
        btnDownloadArchives = findViewById(R.id.btnDownloadArchives)

        tvTelemetryLog.text = "Waiting for live sensor data...\n"
    }

    private fun setupListeners() {
        socketManager.setListener(this)

        btnConnect.setOnClickListener {
            val url = etServerUrl.text.toString().trim()
            if (url.isNotEmpty()) {
                prefs.edit().putString(KEY_SERVER_URL, url).apply()
                connectToTarget(url)
            }
        }

        btnPlayPause.setOnClickListener {
            togglePlayback()
        }

        btnDownloadArchives.setOnClickListener {
            showArchivesDialog()
        }
    }

    private fun connectToTarget(url: String) {
        tvConnectionStatus.text = "● CONNECTING..."
        tvConnectionStatus.setTextColor(Color.parseColor("#FBBF24"))

        socketManager.disconnect()
        socketManager.connect(url)

        pollActiveSession(url)
    }

    private fun pollActiveSession(url: String) {
        lastSessionPollMs = System.currentTimeMillis()
        apiClient.fetchActiveSessions(url,
            onSuccess = { sessions ->
                if (sessions.isNotEmpty()) {
                    val s = sessions.first()
                    activeSessionId = s.session_id
                    activeClientId = s.client_id ?: s.client_name ?: activeClientId
                    activeClientName = s.client_name ?: activeClientId ?: "Target Phone"
                    tvDeviceHeader.text = "Target Device: $activeClientName"
                    tvSessionMeta.text = "Session: ${s.session_id} | Mode: ${s.stream_type ?: "Stealth"}"
                } else {
                    activeSessionId = null
                    val label = activeClientName ?: activeClientId
                    tvDeviceHeader.text = if (!label.isNullOrBlank()) {
                        "Target Device: $label (Standby)"
                    } else {
                        "Target Device: Standby (No active stream)"
                    }
                    tvSessionMeta.text = "Session: Waiting... | Mode: Standby"
                }
            },
            onError = { err ->
                tvSessionMeta.text = "Session sync: $err"
            }
        )
    }

    private fun togglePlayback() {
        val currentStatus = MonitorPlaybackService.playbackState.value
        val url = etServerUrl.text.toString().trim()

        if (currentStatus == MonitorPlaybackService.Companion.PlaybackStatus.PLAYING ||
            currentStatus == MonitorPlaybackService.Companion.PlaybackStatus.CONNECTING) {
            MonitorPlaybackService.stopListening(this)
        } else {
            val sid = activeSessionId
            if (sid.isNullOrBlank()) {
                Toast.makeText(this, "No active broadcast session found on server", Toast.LENGTH_SHORT).show()
                pollActiveSession(url)
                return
            }
            val base = url.removeSuffix("/")
            val hlsUrl = "$base/storage/sessions/$sid/hls/live.m3u8"
            MonitorPlaybackService.startListening(this, hlsUrl, sid, activeClientName)
        }
    }

    private fun observePlaybackState() {
        lifecycleScope.launch {
            MonitorPlaybackService.playbackState.collectLatest { status ->
                when (status) {
                    MonitorPlaybackService.Companion.PlaybackStatus.PLAYING -> {
                        btnPlayPause.text = "⏹  STOP LISTENING"
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
                        tvPlayerState.text = "LIVE PLAYING"
                        tvPlayerState.setTextColor(Color.parseColor("#34D399"))
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.CONNECTING -> {
                        btnPlayPause.text = "⏳ CONNECTING..."
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D97706"))
                        tvPlayerState.text = "BUFFERING"
                        tvPlayerState.setTextColor(Color.parseColor("#FBBF24"))
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.STOPPED,
                    MonitorPlaybackService.Companion.PlaybackStatus.IDLE -> {
                        btnPlayPause.text = "▶  START LIVE LISTENING"
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#059669"))
                        tvPlayerState.text = "IDLE"
                        tvPlayerState.setTextColor(Color.parseColor("#9CA3AF"))
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.ERROR -> {
                        btnPlayPause.text = "▶  RETRY LISTENING"
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#B91C1C"))
                        tvPlayerState.text = "RECONNECTING..."
                        tvPlayerState.setTextColor(Color.parseColor("#F87171"))
                    }
                }
            }
        }
    }

    override fun onConnected() {
        tvConnectionStatus.text = "● LIVE CONNECTED"
        tvConnectionStatus.setTextColor(Color.parseColor("#34D399"))
    }

    override fun onDisconnected(reason: String) {
        tvConnectionStatus.text = "● DISCONNECTED"
        tvConnectionStatus.setTextColor(Color.parseColor("#F87171"))
    }

    override fun onDeviceOnline(clientId: String?) {
        if (!clientId.isNullOrBlank()) {
            activeClientId = clientId
            if (activeClientName.isNullOrBlank()) {
                activeClientName = clientId
            }
            if (activeSessionId.isNullOrBlank()) {
                tvDeviceHeader.text = "Target Device: $clientId (Online)"
            }
        }
        val url = etServerUrl.text.toString().trim()
        if (url.isNotEmpty()) {
            pollActiveSession(url)
        }
    }

    override fun onTelemetryReceived(telemetry: TelemetryEvent) {
        if (!telemetry.clientId.isNullOrBlank()) {
            activeClientId = telemetry.clientId
            if (activeClientName.isNullOrBlank()) {
                activeClientName = telemetry.clientId
                if (activeSessionId.isNullOrBlank()) {
                    tvDeviceHeader.text = "Target Device: $activeClientName (Standby)"
                }
            }
        }
        if (activeSessionId.isNullOrBlank() && System.currentTimeMillis() - lastSessionPollMs >= 5000L) {
            val url = etServerUrl.text.toString().trim()
            if (url.isNotEmpty()) pollActiveSession(url)
        }

        // 1. Update Battery
        telemetry.battery?.let { bat ->
            val pwrCode = telemetry.powerSource ?: "CBAT"
            val pwr = when (pwrCode) {
                "CAC" -> "AC"
                "CUSB" -> "USB"
                "CWIR" -> "Wireless"
                else -> "Bat"
            }
            tvHudBattery.text = "🔋 Battery: $bat% ($pwr)"
            when {
                bat <= 15 -> tvHudBattery.setTextColor(Color.parseColor("#EF4444"))
                bat <= 30 -> tvHudBattery.setTextColor(Color.parseColor("#F59E0B"))
                else -> tvHudBattery.setTextColor(Color.parseColor("#10B981"))
            }
        }

        // 2. Update Screen state
        if (telemetry.screenOn != null) {
            if (telemetry.screenOn) {
                val lockStatus = if (telemetry.isUnlocked == true) "Unlocked" else "Locked"
                tvHudScreen.text = "📱 Screen: ON ($lockStatus)"
                tvHudScreen.setTextColor(Color.parseColor("#60A5FA"))
            } else {
                tvHudScreen.text = "🌑 Screen: OFF"
                tvHudScreen.setTextColor(Color.parseColor("#9CA3AF"))
            }
        }

        // 3. Posture & Motion
        if (telemetry.posture != null || telemetry.isMoving != null) {
            val p = when (telemetry.posture) {
                "POCK" -> "Pocket"
                "DESK" -> "Desk"
                "HAND", "OPEN" -> "Hand"
                else -> telemetry.posture ?: "--"
            }
            val m = if (telemetry.isMoving == true) "🏃 Moving" else "🪑 Still"
            tvHudPosture.text = "✋ Posture: $p | $m"
        }

        // 4. Call Detection & Banner
        val callCode = telemetry.callCode ?: "AIDLE"
        val callApp = telemetry.callApp ?: "Phone"
        val isCallActive = callCode != "AIDLE"

        if (isCallActive) {
            tvHudCall.text = "📞 Call: $callApp"
            tvHudCall.setTextColor(Color.parseColor("#10B981"))

            cardCallBanner.visibility = View.VISIBLE
            tvCallTitle.text = "$callApp Call Active"
            tvCallSubtitle.text = "Audio stream active • Code: $callCode"
            tvCallIcon.text = "🟢"
        } else {
            tvHudCall.text = "📞 Call: Idle"
            tvHudCall.setTextColor(Color.parseColor("#9CA3AF"))
            cardCallBanner.visibility = View.GONE
        }

        // 5. Audio Route
        telemetry.route?.let { r ->
            val name = when (r) {
                "SPK" -> "Speaker"
                "JCK" -> "Wired Jack"
                "BLU" -> "Bluetooth"
                else -> r
            }
            tvHudAudio.text = "🔊 Audio: $name"
        }

        // 6. DND & Vibrator
        val dndText = if (telemetry.dnd == true) "🔕 DND: ON (${telemetry.dndMode ?: "Active"})" else "🔔 DND: OFF"
        val vibText = if (telemetry.isVibrating == true) " | 📳 Vib" else ""
        tvHudDnd.text = "$dndText$vibText"

        // 7. Storage
        telemetry.storageMb?.let { s ->
            tvHudStorage.text = "💾 Free: ${s}MB"
        }

        // 8. Time in IST
        telemetry.timestamp_ist?.let { ist ->
            tvHudTime.text = "🕒 $ist"
        }

        // 9. Main App Last Button & Auto-Stop vs User-Click Comparison
        telemetry.lastMainBtn?.let { btn ->
            val atStr = telemetry.lastMainBtnAt?.takeIf { it > 0L }?.let { ms ->
                java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
                }.format(java.util.Date(ms)) + " IST"
            }
            val label = when (btn.uppercase()) {
                "START" -> "▶ Start" + (atStr?.let { " ($it)" } ?: "")
                "STOP" -> "⏹ Stop" + (atStr?.let { " ($it)" } ?: "")
                else -> "None"
            }
            tvHudMainBtn.text = "🎮 App Btn: $label"
        }

        if (!telemetry.controlComparison.isNullOrBlank() || telemetry.autoStopped != null) {
            val txt = telemetry.controlComparison ?: telemetry.lastStopReason ?: "--"
            tvHudStopCompare.text = txt
            when {
                telemetry.autoStopped == true -> tvHudStopCompare.setTextColor(Color.parseColor("#EF4444"))
                telemetry.mainRecording == true -> tvHudStopCompare.setTextColor(Color.parseColor("#10B981"))
                telemetry.lastStopSource == "USER_CLICK" -> tvHudStopCompare.setTextColor(Color.parseColor("#60A5FA"))
                else -> tvHudStopCompare.setTextColor(Color.parseColor("#9CA3AF"))
            }
        }
    }

    override fun onRawTelemetryLine(line: String) {
        // Pure telemetry line appended directly to the pure feed
        telemetryFeedLines.add(line)
        if (telemetryFeedLines.size > MAX_LOG_LINES) {
            telemetryFeedLines.removeAt(0)
        }

        val sb = StringBuilder()
        for (l in telemetryFeedLines) {
            sb.append(l).append("\n")
        }
        tvTelemetryLog.text = sb.toString()

        scrollTelemetry.post {
            scrollTelemetry.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun showArchivesDialog() {
        val sid = activeSessionId?.takeIf { it.isNotBlank() }
        val cid = activeClientId?.takeIf { it.isNotBlank() }
        val url = etServerUrl.text.toString().trim()

        if (sid == null && cid == null) {
            Toast.makeText(this, "No active session or device ID loaded yet", Toast.LENGTH_SHORT).show()
            if (url.isNotEmpty()) pollActiveSession(url)
            return
        }

        Toast.makeText(this, "Fetching 1-hour telemetry archives...", Toast.LENGTH_SHORT).show()

        data class ArchiveEntry(
            val isDevice: Boolean,
            val sourceKey: String,
            val item: ArchiveFileItem
        )

        val entries = ArrayList<ArchiveEntry>()
        val expected = (if (cid != null) 1 else 0) + (if (sid != null) 1 else 0)
        var completed = 0
        var successes = 0
        var lastError: String? = null

        fun onPartDone() {
            completed++
            if (completed < expected) return

            if (entries.isEmpty()) {
                val msg = if (successes > 0) {
                    "No 1-hour archive files yet"
                } else {
                    "Failed loading archives: ${lastError ?: "Unknown error"}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                return
            }

            entries.sortByDescending { it.item.name }
            val items = entries.map { entry ->
                val tag = if (entry.isDevice) "Device" else "Session"
                "[$tag] ${entry.item.name} (${entry.item.size / 1024} KB)"
            }.toTypedArray()

            val titleKey = cid ?: sid ?: ""
            AlertDialog.Builder(this)
                .setTitle("📁 1-Hour Telemetry Archives ($titleKey)")
                .setItems(items) { _, which ->
                    val selected = entries[which]
                    downloadAndDisplayArchive(url, selected.isDevice, selected.sourceKey, selected.item.name)
                }
                .setNegativeButton("Close", null)
                .show()
        }

        if (cid != null) {
            apiClient.fetchDeviceArchiveFiles(url, cid,
                onSuccess = { files ->
                    successes++
                    files.forEach { entries.add(ArchiveEntry(true, cid, it)) }
                    onPartDone()
                },
                onError = { err ->
                    lastError = err
                    onPartDone()
                }
            )
        }
        if (sid != null) {
            apiClient.fetchArchiveFiles(url, sid,
                onSuccess = { files ->
                    successes++
                    files.forEach { entries.add(ArchiveEntry(false, sid, it)) }
                    onPartDone()
                },
                onError = { err ->
                    lastError = err
                    onPartDone()
                }
            )
        }
    }

    private fun downloadAndDisplayArchive(url: String, isDevice: Boolean, sourceKey: String, fileName: String) {
        val destFile = File(cacheDir, fileName)
        Toast.makeText(this, "Downloading $fileName...", Toast.LENGTH_SHORT).show()

        val onSuccess: (File) -> Unit = { downloadedFile ->
            try {
                val decompressed = if (fileName.endsWith(".gz", ignoreCase = true)) {
                    decompressGzip(downloadedFile)
                } else {
                    downloadedFile.readText(Charsets.UTF_8)
                }
                showArchiveContentDialog(fileName, decompressed)
            } catch (e: Exception) {
                Toast.makeText(this, "Decompress error: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
        val onError: (String) -> Unit = { err ->
            Toast.makeText(this, "Download failed: $err", Toast.LENGTH_LONG).show()
        }

        if (isDevice) {
            apiClient.downloadDeviceArchiveFile(url, sourceKey, fileName, destFile, onSuccess, onError)
        } else {
            apiClient.downloadArchiveFile(url, sourceKey, fileName, destFile, onSuccess, onError)
        }
    }

    private fun decompressGzip(file: File): String {
        val sb = StringBuilder()
        FileInputStream(file).use { fis ->
            GZIPInputStream(fis).use { gis ->
                InputStreamReader(gis, Charsets.UTF_8).use { reader ->
                    reader.forEachLine { line ->
                        sb.append(line).append("\n")
                    }
                }
            }
        }
        return sb.toString()
    }

    private fun showArchiveContentDialog(title: String, content: String) {
        val sv = ScrollView(this)
        val tv = TextView(this).apply {
            text = content
            setTextColor(Color.parseColor("#34D399"))
            textSize = 11f
            typeface = android.graphics.Typeface.MONOSPACE
            setPadding(32, 24, 32, 24)
            setBackgroundColor(Color.parseColor("#0B0D14"))
        }
        sv.addView(tv)

        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("Done", null)
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.POST_NOTIFICATIONS),
                    101
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        socketManager.disconnect()
    }
}
