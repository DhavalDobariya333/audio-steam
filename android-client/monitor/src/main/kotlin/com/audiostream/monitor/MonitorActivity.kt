package com.audiostream.monitor

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

class MonitorActivity : AppCompatActivity(), MonitorSocketManager.SocketEventListener {

    companion object {
        private const val PREFS_NAME = "stealth_monitor_prefs"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_STEALTH_UNLOCKED = "stealth_unlocked"
        private const val KEY_VIEW_MODE = "view_mode"
        private const val DEFAULT_SERVER_URL = "https://audio-steam-server.onrender.com"
        private const val DEFAULT_STEALTH_ROUTE = "/c-ctrl-9842"
        private const val MAX_LOG_LINES = 300
    }

    private lateinit var prefs: SharedPreferences
    private val socketManager = MonitorSocketManager()
    private val apiClient = MonitorApiClient()

    // Top bar & Mode controls
    private lateinit var tvAppTitle: TextView
    private lateinit var tvConnectionStatus: TextView
    private lateinit var btnToggleServerBar: TextView
    private lateinit var btnModeWeb: Button
    private lateinit var btnModeNative: Button
    private lateinit var layoutServerBar: LinearLayout
    private lateinit var etServerUrl: EditText
    private lateinit var btnConnect: Button
    private lateinit var btnOpenMainPortal: Button
    private lateinit var btnOpenHiddenPortal: Button
    private lateinit var btnLockStealth: Button
    private lateinit var btnReloadDashboard: Button
    private lateinit var layoutMiniAudioStrip: LinearLayout
    private lateinit var tvMiniAudioStatus: TextView
    private lateinit var btnMiniAudioStop: TextView
    private lateinit var progressWebLoading: ProgressBar

    // Embedded WebView Dashboard
    private lateinit var containerWebDashboard: FrameLayout
    private lateinit var webViewDashboard: WebView
    private lateinit var layoutWebError: LinearLayout
    private lateinit var tvWebErrorMsg: TextView
    private lateinit var btnWebRetry: Button
    private lateinit var btnWebOpenUrlBar: Button

    // Native 24/7 Audio & Telemetry Mode
    private lateinit var containerNativeMonitor: ScrollView
    private lateinit var tvDeviceHeader: TextView
    private lateinit var tvSessionMeta: TextView
    private lateinit var spinnerTargetDevice: Spinner
    private lateinit var tvPlayerState: TextView
    private lateinit var btnPlayPause: Button
    private lateinit var btnToggleRemoteCard: TextView
    private lateinit var bodyRemoteCard: LinearLayout
    private lateinit var btnRemoteStart: Button
    private lateinit var btnRemoteStop: Button
    private lateinit var btnRemoteRestartMic: Button
    private lateinit var btnRemoteEco: Button
    private lateinit var btnRemoteNoise: Button
    private lateinit var btnRemoteSync: Button
    private lateinit var cardCallBanner: LinearLayout
    private lateinit var tvCallIcon: TextView
    private lateinit var tvCallTitle: TextView
    private lateinit var tvCallSubtitle: TextView

    // Native Collapsible Section Toggles
    private lateinit var btnToggleSessionCard: TextView
    private lateinit var bodySessionCard: LinearLayout
    private lateinit var btnTogglePlayerCard: TextView
    private lateinit var bodyPlayerCard: LinearLayout
    private lateinit var btnToggleHudCard: TextView
    private lateinit var bodyHudCard: LinearLayout
    private lateinit var btnToggleFeedCard: TextView
    private lateinit var bodyFeedCard: LinearLayout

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
    private var currentEcoMode: Boolean = false
    private var currentNoiseSuppression: Boolean = false
    private val knownSessions = ArrayList<SessionItem>()
    private val knownDevices = ArrayList<DeviceStatusItem>()
    private val targetDeviceIds = ArrayList<String>()
    private var isUpdatingSpinner: Boolean = false

    private var isWebMode: Boolean = true
    private var isServerBarOpen: Boolean = false
    private var isStealthUnlocked: Boolean = false
    private var secretTapCount: Int = 0
    private var lastSecretTapMs: Long = 0L
    private var webMainFrameHadError: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_monitor)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isStealthUnlocked = prefs.getBoolean(KEY_STEALTH_UNLOCKED, false)
        isWebMode = prefs.getString(KEY_VIEW_MODE, "web") != "native"

        initViews()
        setupWebView()
        setupListeners()
        setupBackNavigation()
        observePlaybackState()
        requestNotificationPermission()

        val savedUrl = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        etServerUrl.setText(savedUrl)

        // Show server bar automatically on first launch until user enters a server URL
        val hasCustomUrl = prefs.contains(KEY_SERVER_URL) && savedUrl != DEFAULT_SERVER_URL
        setServerBarOpen(!hasCustomUrl)

        applyStealthUiState()
        setActiveMode(isWebMode)
        connectToTarget(savedUrl)
    }

    private fun initViews() {
        tvAppTitle = findViewById(R.id.tvAppTitle)
        tvConnectionStatus = findViewById(R.id.tvConnectionStatus)
        btnToggleServerBar = findViewById(R.id.btnToggleServerBar)
        btnModeWeb = findViewById(R.id.btnModeWeb)
        btnModeNative = findViewById(R.id.btnModeNative)
        layoutServerBar = findViewById(R.id.layoutServerBar)
        etServerUrl = findViewById(R.id.etServerUrl)
        btnConnect = findViewById(R.id.btnConnect)
        btnOpenMainPortal = findViewById(R.id.btnOpenMainPortal)
        btnOpenHiddenPortal = findViewById(R.id.btnOpenHiddenPortal)
        btnLockStealth = findViewById(R.id.btnLockStealth)
        btnReloadDashboard = findViewById(R.id.btnReloadDashboard)
        layoutMiniAudioStrip = findViewById(R.id.layoutMiniAudioStrip)
        tvMiniAudioStatus = findViewById(R.id.tvMiniAudioStatus)
        btnMiniAudioStop = findViewById(R.id.btnMiniAudioStop)
        progressWebLoading = findViewById(R.id.progressWebLoading)

        containerWebDashboard = findViewById(R.id.containerWebDashboard)
        webViewDashboard = findViewById(R.id.webViewDashboard)
        layoutWebError = findViewById(R.id.layoutWebError)
        tvWebErrorMsg = findViewById(R.id.tvWebErrorMsg)
        btnWebRetry = findViewById(R.id.btnWebRetry)
        btnWebOpenUrlBar = findViewById(R.id.btnWebOpenUrlBar)

        containerNativeMonitor = findViewById(R.id.containerNativeMonitor)
        tvDeviceHeader = findViewById(R.id.tvDeviceHeader)
        tvSessionMeta = findViewById(R.id.tvSessionMeta)
        spinnerTargetDevice = findViewById(R.id.spinnerTargetDevice)
        tvPlayerState = findViewById(R.id.tvPlayerState)
        btnPlayPause = findViewById(R.id.btnPlayPause)
        btnToggleRemoteCard = findViewById(R.id.btnToggleRemoteCard)
        bodyRemoteCard = findViewById(R.id.bodyRemoteCard)
        btnRemoteStart = findViewById(R.id.btnRemoteStart)
        btnRemoteStop = findViewById(R.id.btnRemoteStop)
        btnRemoteRestartMic = findViewById(R.id.btnRemoteRestartMic)
        btnRemoteEco = findViewById(R.id.btnRemoteEco)
        btnRemoteNoise = findViewById(R.id.btnRemoteNoise)
        btnRemoteSync = findViewById(R.id.btnRemoteSync)
        cardCallBanner = findViewById(R.id.cardCallBanner)
        tvCallIcon = findViewById(R.id.tvCallIcon)
        tvCallTitle = findViewById(R.id.tvCallTitle)
        tvCallSubtitle = findViewById(R.id.tvCallSubtitle)

        btnToggleSessionCard = findViewById(R.id.btnToggleSessionCard)
        bodySessionCard = findViewById(R.id.bodySessionCard)
        btnTogglePlayerCard = findViewById(R.id.btnTogglePlayerCard)
        bodyPlayerCard = findViewById(R.id.bodyPlayerCard)
        btnToggleHudCard = findViewById(R.id.btnToggleHudCard)
        bodyHudCard = findViewById(R.id.bodyHudCard)
        btnToggleFeedCard = findViewById(R.id.btnToggleFeedCard)
        bodyFeedCard = findViewById(R.id.bodyFeedCard)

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

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webViewDashboard, true)

        webViewDashboard.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            useWideViewPort = true
            loadWithOverviewMode = true
            allowFileAccess = true
            builtInZoomControls = false
            displayZoomControls = false
        }

        webViewDashboard.addJavascriptInterface(MonitorWebBridge(), "AndroidMonitorBridge")

        webViewDashboard.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress in 1..99) {
                    progressWebLoading.visibility = View.VISIBLE
                    progressWebLoading.progress = newProgress
                } else {
                    progressWebLoading.visibility = View.GONE
                }
            }
        }

        webViewDashboard.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                webMainFrameHadError = false
                layoutWebError.visibility = View.GONE
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                progressWebLoading.visibility = View.GONE
                CookieManager.getInstance().flush()
                if (!webMainFrameHadError) {
                    layoutWebError.visibility = View.GONE
                }
                if (url != null && url.contains(DEFAULT_STEALTH_ROUTE)) {
                    if (!isStealthUnlocked) {
                        isStealthUnlocked = true
                        prefs.edit().putBoolean(KEY_STEALTH_UNLOCKED, true).apply()
                        applyStealthUiState()
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    webMainFrameHadError = true
                    tvWebErrorMsg.text = error?.description?.toString()
                        ?: "Check your Server URL or network connection."
                    layoutWebError.visibility = View.VISIBLE
                }
            }
        }

        webViewDashboard.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleWebDownload(url, userAgent, contentDisposition, mimeType)
        }
    }

    private fun handleWebDownload(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        if (url.startsWith("blob:", ignoreCase = true)) {
            val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
                .ifBlank { "audio_export_${System.currentTimeMillis()}.wav" }
            val safeName = guessedName.replace("'", "")
            val safeMime = (mimeType ?: "application/octet-stream").replace("'", "")
            val js = """
                (function() {
                    fetch('$url').then(function(r) { return r.blob(); }).then(function(blob) {
                        var reader = new FileReader();
                        reader.onloadend = function() {
                            if (window.AndroidMonitorBridge) {
                                window.AndroidMonitorBridge.saveBlobFile(reader.result, '$safeName', blob.type || '$safeMime');
                            }
                        };
                        reader.readAsDataURL(blob);
                    }).catch(function(err) {
                        console.error('Blob download error:', err);
                    });
                })();
            """.trimIndent()
            webViewDashboard.evaluateJavascript(js, null)
            return
        }

        try {
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(Uri.parse(url))
            val cookies = CookieManager.getInstance().getCookie(url)
            if (!cookies.isNullOrBlank()) {
                request.addRequestHeader("Cookie", cookies)
            }
            if (!userAgent.isNullOrBlank()) {
                request.addRequestHeader("User-Agent", userAgent)
            }
            request.setMimeType(mimeType)
            request.setTitle(fileName)
            request.setDescription("Downloading from Audio Stream Dashboard")
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)

            val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            dm.enqueue(request)
            Toast.makeText(this, "Downloading $fileName...", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    inner class MonitorWebBridge {
        @JavascriptInterface
        fun saveBlobFile(dataUrl: String, fileName: String, mimeType: String) {
            try {
                val base64Part = dataUrl.substringAfter("base64,", "")
                if (base64Part.isEmpty()) return
                val bytes = Base64.decode(base64Part, Base64.DEFAULT)
                val safeFileName = fileName.replace(Regex("[^a-zA-Z0-9._-]"), "_")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, safeFileName)
                        put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
                        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (uri != null) {
                        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                    }
                } else {
                    val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (!dir.exists()) dir.mkdirs()
                    FileOutputStream(File(dir, safeFileName)).use { it.write(bytes) }
                }

                runOnUiThread {
                    Toast.makeText(this@MonitorActivity, "Saved to Downloads: $safeFileName", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MonitorActivity, "Export save error: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun setupListeners() {
        socketManager.setListener(this)

        // Secret 6-tap trigger on header title to open/unlock hidden stealth portal
        tvAppTitle.setOnClickListener {
            val now = System.currentTimeMillis()
            secretTapCount = if (now - lastSecretTapMs < 550L) secretTapCount + 1 else 1
            lastSecretTapMs = now
            if (secretTapCount >= 6) {
                secretTapCount = 0
                isStealthUnlocked = true
                prefs.edit().putBoolean(KEY_STEALTH_UNLOCKED, true).apply()
                applyStealthUiState()
                openHiddenPortal()
            }
        }

        btnToggleServerBar.setOnClickListener {
            setServerBarOpen(!isServerBarOpen)
        }

        btnModeWeb.setOnClickListener { setActiveMode(true) }
        btnModeNative.setOnClickListener { setActiveMode(false) }

        btnConnect.setOnClickListener {
            val url = normalizeServerUrl(etServerUrl.text.toString())
            if (url.isNotEmpty()) {
                etServerUrl.setText(url)
                prefs.edit().putString(KEY_SERVER_URL, url).apply()
                connectToTarget(url)
                setServerBarOpen(false)
            }
        }

        btnOpenMainPortal.setOnClickListener {
            val base = currentBaseUrl()
            if (base.isNotEmpty()) {
                setActiveMode(true)
                webViewDashboard.loadUrl("$base/")
            }
        }

        btnOpenHiddenPortal.setOnClickListener {
            openHiddenPortal()
        }

        btnLockStealth.setOnClickListener {
            isStealthUnlocked = false
            prefs.edit().putBoolean(KEY_STEALTH_UNLOCKED, false).apply()
            applyStealthUiState()
            val base = currentBaseUrl()
            if (base.isNotEmpty()) {
                webViewDashboard.loadUrl("$base/")
            }
            Toast.makeText(this, "Hidden portal tucked away", Toast.LENGTH_SHORT).show()
        }

        btnReloadDashboard.setOnClickListener {
            val url = currentBaseUrl()
            if (url.isNotEmpty()) {
                pollActiveSession(url)
            }
            if (webViewDashboard.url.isNullOrBlank()) {
                loadDashboardUrl()
            } else {
                webViewDashboard.reload()
            }
        }

        btnWebRetry.setOnClickListener {
            layoutWebError.visibility = View.GONE
            if (webViewDashboard.url.isNullOrBlank()) {
                loadDashboardUrl()
            } else {
                webViewDashboard.reload()
            }
        }

        btnWebOpenUrlBar.setOnClickListener {
            setServerBarOpen(true)
            etServerUrl.requestFocus()
        }

        btnMiniAudioStop.setOnClickListener {
            MonitorPlaybackService.stopListening(this)
        }

        btnPlayPause.setOnClickListener {
            togglePlayback()
        }

        btnDownloadArchives.setOnClickListener {
            showArchivesDialog()
        }

        bindCollapsibleSection(btnToggleSessionCard, bodySessionCard)
        bindCollapsibleSection(btnTogglePlayerCard, bodyPlayerCard)
        bindCollapsibleSection(btnToggleRemoteCard, bodyRemoteCard)
        bindCollapsibleSection(btnToggleHudCard, bodyHudCard)
        bindCollapsibleSection(btnToggleFeedCard, bodyFeedCard)

        spinnerTargetDevice.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isUpdatingSpinner) return
                val selectedId = targetDeviceIds.getOrNull(position) ?: return
                if (selectedId != activeClientId) {
                    selectTargetDevice(selectedId)
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        btnRemoteStart.setOnClickListener { sendRemoteCommand("START") }
        btnRemoteStop.setOnClickListener { sendRemoteCommand("STOP") }
        btnRemoteRestartMic.setOnClickListener { sendRemoteRestartMic() }
        btnRemoteEco.setOnClickListener { toggleRemoteEco() }
        btnRemoteNoise.setOnClickListener { toggleRemoteNoiseSuppression() }
        btnRemoteSync.setOnClickListener { syncRemoteTelemetry() }
    }

    private fun bindCollapsibleSection(toggleBtn: TextView, body: View) {
        toggleBtn.setOnClickListener {
            val isVisible = body.visibility == View.VISIBLE
            body.visibility = if (isVisible) View.GONE else View.VISIBLE
            toggleBtn.text = if (isVisible) "▸ Open" else "▾ Hide"
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isWebMode && webViewDashboard.canGoBack()) {
                    webViewDashboard.goBack()
                } else if (!isWebMode) {
                    setActiveMode(true)
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setServerBarOpen(open: Boolean) {
        isServerBarOpen = open
        layoutServerBar.visibility = if (open) View.VISIBLE else View.GONE
        btnToggleServerBar.text = if (open) "▴ Hide" else "▾ Open"
    }

    private fun applyStealthUiState() {
        if (isStealthUnlocked) {
            tvAppTitle.text = "🕵️ Stealth Monitor"
            btnOpenHiddenPortal.visibility = View.VISIBLE
            btnLockStealth.visibility = View.VISIBLE
        } else {
            tvAppTitle.text = "📁 Audio Archive"
            btnOpenHiddenPortal.visibility = View.GONE
            btnLockStealth.visibility = View.GONE
        }
    }

    private fun setActiveMode(webMode: Boolean) {
        isWebMode = webMode
        prefs.edit().putString(KEY_VIEW_MODE, if (webMode) "web" else "native").apply()

        if (webMode) {
            containerWebDashboard.visibility = View.VISIBLE
            containerNativeMonitor.visibility = View.GONE
            btnModeWeb.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#7C5CFC"))
            btnModeWeb.setTextColor(Color.WHITE)
            btnModeNative.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#191C2E"))
            btnModeNative.setTextColor(Color.parseColor("#9CA3AF"))
        } else {
            containerWebDashboard.visibility = View.GONE
            containerNativeMonitor.visibility = View.VISIBLE
            btnModeNative.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#059669"))
            btnModeNative.setTextColor(Color.WHITE)
            btnModeWeb.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#191C2E"))
            btnModeWeb.setTextColor(Color.parseColor("#9CA3AF"))
        }
    }

    private fun normalizeServerUrl(raw: String): String {
        val trimmed = raw.trim().removeSuffix("/")
        if (trimmed.isEmpty()) return ""
        return if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) {
            trimmed
        } else {
            "https://$trimmed"
        }
    }

    private fun currentBaseUrl(): String = normalizeServerUrl(etServerUrl.text.toString())

    private fun openHiddenPortal() {
        val base = currentBaseUrl()
        if (base.isEmpty()) return
        setActiveMode(true)
        val currentUrl = webViewDashboard.url ?: ""
        if (currentUrl.startsWith(base) && !currentUrl.contains("/login")) {
            // Try official 6-tap portal endpoint first; falls back to stealth route or login
            val js = """
                (function() {
                    fetch('/api/v1/system/stealth-portal', {
                        method: 'POST',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({ trigger: 'header-sequence', tapSequence: 6 })
                    }).then(function(r) {
                        if (r.ok) return r.json();
                        window.location.href = '$DEFAULT_STEALTH_ROUTE';
                        return null;
                    }).then(function(d) {
                        if (d && d.route) window.location.href = d.route;
                    }).catch(function() {
                        window.location.href = '$DEFAULT_STEALTH_ROUTE';
                    });
                })();
            """.trimIndent()
            webViewDashboard.evaluateJavascript(js, null)
        } else {
            webViewDashboard.loadUrl("$base$DEFAULT_STEALTH_ROUTE")
        }
    }

    private fun loadDashboardUrl() {
        val base = currentBaseUrl()
        if (base.isEmpty()) return
        val targetPath = if (isStealthUnlocked) DEFAULT_STEALTH_ROUTE else "/"
        webViewDashboard.loadUrl("$base$targetPath")
    }

    private fun connectToTarget(url: String) {
        tvConnectionStatus.text = "● CONNECTING"
        tvConnectionStatus.setTextColor(Color.parseColor("#FBBF24"))

        socketManager.disconnect()
        socketManager.connect(url)

        pollActiveSession(url)
        loadDashboardUrl()
    }

    private fun pollActiveSession(url: String) {
        lastSessionPollMs = System.currentTimeMillis()
        apiClient.fetchActiveSessions(
            url,
            onSuccess = { sessions ->
                knownSessions.clear()
                knownSessions.addAll(sessions)
                applyResolvedTargetSession(url)
            },
            onError = { err ->
                tvSessionMeta.text = "Session sync: $err"
            }
        )
        apiClient.fetchDevices(
            url,
            onSuccess = { devices ->
                knownDevices.clear()
                knownDevices.addAll(devices)
                rebuildTargetSpinner()
            },
            onError = { /* non-critical */ }
        )
    }

    private fun applyResolvedTargetSession(url: String) {
        val preferredClient = activeClientId
        val matchedSession = if (!preferredClient.isNullOrBlank()) {
            knownSessions.firstOrNull { (it.client_id ?: it.client_name) == preferredClient }
                ?: knownSessions.firstOrNull()
        } else {
            knownSessions.firstOrNull()
        }

        if (matchedSession != null) {
            val prevSid = activeSessionId
            activeSessionId = matchedSession.session_id
            activeClientId = matchedSession.client_id ?: matchedSession.client_name ?: activeClientId
            activeClientName = matchedSession.client_name ?: activeClientId ?: "Target Phone"
            tvDeviceHeader.text = "Target Device: $activeClientName"
            tvSessionMeta.text = "Session: ${matchedSession.session_id} | Mode: ${matchedSession.stream_type ?: "Stealth"}"

            // Auto-switch ExoPlayer if the target rotated its 1-hour session while Monitor is playing
            val playState = MonitorPlaybackService.playbackState.value
            val serviceSid = MonitorPlaybackService.activeSessionId.value
            if ((playState == MonitorPlaybackService.Companion.PlaybackStatus.PLAYING ||
                    playState == MonitorPlaybackService.Companion.PlaybackStatus.CONNECTING) &&
                !serviceSid.isNullOrBlank() &&
                serviceSid != matchedSession.session_id &&
                prevSid != matchedSession.session_id
            ) {
                val hlsUrl = "$url/storage/sessions/${matchedSession.session_id}/hls/live.m3u8"
                MonitorPlaybackService.startListening(this, hlsUrl, matchedSession.session_id, activeClientName)
                Toast.makeText(this, "🔄 Switched live stream to rotated session", Toast.LENGTH_SHORT).show()
            }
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

        rebuildTargetSpinner()
        activeClientId?.takeIf { it.isNotBlank() }?.let { cid ->
            apiClient.fetchDeviceConfig(url, cid, onSuccess = { cfg ->
                if (cfg != null) {
                    currentEcoMode = cfg.is_eco_mode ?: currentEcoMode
                    currentNoiseSuppression = cfg.noise_suppression ?: currentNoiseSuppression
                    updateRemoteConfigButtons()
                }
            }, onError = { /* ignore */ })
        }
    }

    private fun rebuildTargetSpinner() {
        val ids = LinkedHashSet<String>()
        knownSessions.forEach { s ->
            val id = s.client_id ?: s.client_name
            if (!id.isNullOrBlank()) ids.add(id)
        }
        knownDevices.forEach { d ->
            if (d.client_id.isNotBlank()) ids.add(d.client_id)
        }
        activeClientId?.takeIf { it.isNotBlank() }?.let { ids.add(it) }

        val newList = ids.toList()
        if (newList == targetDeviceIds && spinnerTargetDevice.adapter != null) {
            return
        }
        targetDeviceIds.clear()
        targetDeviceIds.addAll(newList)

        val labels = if (newList.isEmpty()) {
            listOf("Waiting for devices...")
        } else {
            newList.map { cid ->
                val isLive = knownSessions.any { (it.client_id ?: it.client_name) == cid }
                if (isLive) "● $cid (LIVE)" else "○ $cid (Standby)"
            }
        }

        isUpdatingSpinner = true
        val adapter = ArrayAdapter(this, android.R.layout.simple_spinner_item, labels).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        spinnerTargetDevice.adapter = adapter
        val idx = activeClientId?.let { targetDeviceIds.indexOf(it) } ?: -1
        if (idx >= 0) {
            spinnerTargetDevice.setSelection(idx, false)
        }
        isUpdatingSpinner = false
    }

    private fun selectTargetDevice(clientId: String) {
        activeClientId = clientId
        activeClientName = clientId
        val url = currentBaseUrl()
        if (url.isNotEmpty()) {
            applyResolvedTargetSession(url)
        }
    }

    private fun updateRemoteConfigButtons() {
        btnRemoteEco.text = if (currentEcoMode) "⚡ Eco: ON" else "⚡ Eco: OFF"
        btnRemoteEco.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (currentEcoMode) "#065F46" else "#1F2937")
        )
        btnRemoteNoise.text = if (currentNoiseSuppression) "🧹 NS: ON" else "🧹 NS: OFF"
        btnRemoteNoise.backgroundTintList = ColorStateList.valueOf(
            Color.parseColor(if (currentNoiseSuppression) "#0E7490" else "#1F2937")
        )
    }

    private fun sendRemoteCommand(command: String) {
        val cid = activeClientId?.takeIf { it.isNotBlank() } ?: run {
            Toast.makeText(this, "No target device selected", Toast.LENGTH_SHORT).show()
            return
        }
        val url = currentBaseUrl()
        val payload = JSONObject().put("client_id", cid).put("command", command)
        apiClient.postRemoteAction(url, "/api/v1/broadcasts/remote-command", payload,
            onSuccess = { res ->
                val mode = if (res.delivered_via_socket == true) "WS Live" else "Queued"
                Toast.makeText(this, "⚡ $command ($mode) -> $cid", Toast.LENGTH_SHORT).show()
                if (command == "START") {
                    mainHandlerDelayedPoll(url)
                }
            },
            onError = { err -> Toast.makeText(this, "Command failed: $err", Toast.LENGTH_SHORT).show() }
        )
    }

    private fun sendRemoteRestartMic() {
        val cid = activeClientId?.takeIf { it.isNotBlank() } ?: run {
            Toast.makeText(this, "No target device selected", Toast.LENGTH_SHORT).show()
            return
        }
        val url = currentBaseUrl()
        val payload = JSONObject().put("client_id", cid).put("type", "stream")
        apiClient.postRemoteAction(url, "/api/v1/broadcasts/restart", payload,
            onSuccess = { res ->
                val mode = if (res.delivered_via_socket == true) "WS Live" else "Queued"
                Toast.makeText(this, "🔄 Restart Mic ($mode) -> $cid", Toast.LENGTH_SHORT).show()
            },
            onError = { err -> Toast.makeText(this, "Restart failed: $err", Toast.LENGTH_SHORT).show() }
        )
    }

    private fun toggleRemoteEco() {
        val cid = activeClientId?.takeIf { it.isNotBlank() } ?: run {
            Toast.makeText(this, "No target device selected", Toast.LENGTH_SHORT).show()
            return
        }
        val next = !currentEcoMode
        val url = currentBaseUrl()
        val payload = JSONObject().put("client_id", cid).put("enabled", next)
        apiClient.postRemoteAction(url, "/api/v1/broadcasts/eco-mode", payload,
            onSuccess = {
                currentEcoMode = next
                updateRemoteConfigButtons()
                Toast.makeText(this, "⚡ Eco Mode ${if (next) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            },
            onError = { err -> Toast.makeText(this, "Eco failed: $err", Toast.LENGTH_SHORT).show() }
        )
    }

    private fun toggleRemoteNoiseSuppression() {
        val cid = activeClientId?.takeIf { it.isNotBlank() } ?: run {
            Toast.makeText(this, "No target device selected", Toast.LENGTH_SHORT).show()
            return
        }
        val next = !currentNoiseSuppression
        val url = currentBaseUrl()
        val payload = JSONObject().put("client_id", cid).put("enabled", next)
        apiClient.postRemoteAction(url, "/api/v1/broadcasts/noise-suppression", payload,
            onSuccess = {
                currentNoiseSuppression = next
                updateRemoteConfigButtons()
                Toast.makeText(this, "🧹 Noise Smooth ${if (next) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
            },
            onError = { err -> Toast.makeText(this, "Noise toggle failed: $err", Toast.LENGTH_SHORT).show() }
        )
    }

    private fun syncRemoteTelemetry() {
        val cid = activeClientId?.takeIf { it.isNotBlank() } ?: run {
            Toast.makeText(this, "No target device selected", Toast.LENGTH_SHORT).show()
            return
        }
        val url = currentBaseUrl()
        val payload = JSONObject().put("client_id", cid)
        apiClient.postRemoteAction(url, "/api/v1/broadcasts/sync-telemetry", payload,
            onSuccess = { Toast.makeText(this, "📤 Sync Telemetry requested -> $cid", Toast.LENGTH_SHORT).show() },
            onError = { err -> Toast.makeText(this, "Sync failed: $err", Toast.LENGTH_SHORT).show() }
        )
    }

    private fun mainHandlerDelayedPoll(url: String) {
        containerNativeMonitor.postDelayed({
            if (!isFinishing && url.isNotEmpty()) pollActiveSession(url)
        }, 2500L)
    }

    private fun togglePlayback() {
        val currentStatus = MonitorPlaybackService.playbackState.value
        val url = currentBaseUrl()

        if (currentStatus == MonitorPlaybackService.Companion.PlaybackStatus.PLAYING ||
            currentStatus == MonitorPlaybackService.Companion.PlaybackStatus.CONNECTING
        ) {
            MonitorPlaybackService.stopListening(this)
        } else {
            val sid = activeSessionId
            if (sid.isNullOrBlank()) {
                Toast.makeText(this, "No active broadcast session found on server", Toast.LENGTH_SHORT).show()
                if (url.isNotEmpty()) pollActiveSession(url)
                return
            }
            val hlsUrl = "$url/storage/sessions/$sid/hls/live.m3u8"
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
                        layoutMiniAudioStrip.visibility = View.VISIBLE
                        tvMiniAudioStatus.text = "🟢 24/7 Live Audio: ${activeClientName ?: "Active"}"
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.CONNECTING -> {
                        btnPlayPause.text = "⏳ CONNECTING..."
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#D97706"))
                        tvPlayerState.text = "BUFFERING"
                        tvPlayerState.setTextColor(Color.parseColor("#FBBF24"))
                        layoutMiniAudioStrip.visibility = View.VISIBLE
                        tvMiniAudioStatus.text = "⏳ Connecting 24/7 audio stream..."
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.STOPPED,
                    MonitorPlaybackService.Companion.PlaybackStatus.IDLE -> {
                        btnPlayPause.text = "▶  START LIVE LISTENING"
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#059669"))
                        tvPlayerState.text = "IDLE"
                        tvPlayerState.setTextColor(Color.parseColor("#9CA3AF"))
                        layoutMiniAudioStrip.visibility = View.GONE
                    }
                    MonitorPlaybackService.Companion.PlaybackStatus.ERROR -> {
                        btnPlayPause.text = "▶  RETRY LISTENING"
                        btnPlayPause.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#B91C1C"))
                        tvPlayerState.text = "RECONNECTING..."
                        tvPlayerState.setTextColor(Color.parseColor("#F87171"))
                        layoutMiniAudioStrip.visibility = View.VISIBLE
                        tvMiniAudioStatus.text = "⚠️ Reconnecting 24/7 audio..."
                    }
                }
            }
        }
    }

    override fun onConnected() {
        tvConnectionStatus.text = "● LIVE"
        tvConnectionStatus.setTextColor(Color.parseColor("#34D399"))
    }

    override fun onDisconnected(reason: String) {
        tvConnectionStatus.text = "● OFFLINE"
        tvConnectionStatus.setTextColor(Color.parseColor("#F87171"))
    }

    override fun onDeviceOnline(clientId: String?) {
        if (!clientId.isNullOrBlank()) {
            if (activeClientId.isNullOrBlank()) {
                activeClientId = clientId
                activeClientName = clientId
            }
            if (activeSessionId.isNullOrBlank() && activeClientId == clientId) {
                tvDeviceHeader.text = "Target Device: $clientId (Online)"
            }
        }
        val url = currentBaseUrl()
        if (url.isNotEmpty()) {
            pollActiveSession(url)
        }
    }

    override fun onDeviceStatusUpdated(clientId: String?, status: String?) {
        if (clientId != null && (status == "recording" || status == "idle" || status == "offline")) {
            val url = currentBaseUrl()
            if (url.isNotEmpty() && System.currentTimeMillis() - lastSessionPollMs >= 2000L) {
                pollActiveSession(url)
            }
        }
    }

    override fun onConfigUpdated(clientId: String?, ecoMode: Boolean?, noiseSuppression: Boolean?) {
        if (!clientId.isNullOrBlank() && !activeClientId.isNullOrBlank() && clientId != activeClientId) return
        ecoMode?.let { currentEcoMode = it }
        noiseSuppression?.let { currentNoiseSuppression = it }
        updateRemoteConfigButtons()
    }

    override fun onTelemetryReceived(telemetry: TelemetryEvent) {
        if (!telemetry.clientId.isNullOrBlank()) {
            if (activeClientId.isNullOrBlank()) {
                activeClientId = telemetry.clientId
                activeClientName = telemetry.clientId
                rebuildTargetSpinner()
                if (activeSessionId.isNullOrBlank()) {
                    tvDeviceHeader.text = "Target Device: $activeClientName (Standby)"
                }
            } else if (telemetry.clientId != activeClientId) {
                // Keep spinner aware of other devices without hijacking selected target HUD
                if (!targetDeviceIds.contains(telemetry.clientId)) {
                    rebuildTargetSpinner()
                }
                return
            }
        }
        telemetry.ecoMode?.let { currentEcoMode = it }
        telemetry.noiseSuppression?.let { currentNoiseSuppression = it }
        if (telemetry.ecoMode != null || telemetry.noiseSuppression != null) {
            updateRemoteConfigButtons()
        }
        if (activeSessionId.isNullOrBlank() && System.currentTimeMillis() - lastSessionPollMs >= 5000L) {
            val url = currentBaseUrl()
            if (url.isNotEmpty()) pollActiveSession(url)
        }

        telemetry.battery?.let { bat ->
            val pwr = when (telemetry.powerSource ?: "CBAT") {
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

        telemetry.route?.let { r ->
            val name = when (r) {
                "SPK" -> "Speaker"
                "JCK" -> "Wired Jack"
                "BLU" -> "Bluetooth"
                else -> r
            }
            tvHudAudio.text = "🔊 Audio: $name"
        }

        val dndText = if (telemetry.dnd == true) "🔕 DND: ON (${telemetry.dndMode ?: "Active"})" else "🔔 DND: OFF"
        val vibText = if (telemetry.isVibrating == true) " | 📳 Vib" else ""
        tvHudDnd.text = "$dndText$vibText"

        telemetry.storageMb?.let { s ->
            tvHudStorage.text = "💾 Free: ${s}MB"
        }

        telemetry.timestamp_ist?.let { ist ->
            tvHudTime.text = "🕒 $ist"
        }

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
        val url = currentBaseUrl()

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
            apiClient.fetchDeviceArchiveFiles(
                url, cid,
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
            apiClient.fetchArchiveFiles(
                url, sid,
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
                != PackageManager.PERMISSION_GRANTED
            ) {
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
        webViewDashboard.destroy()
        socketManager.disconnect()
    }
}
