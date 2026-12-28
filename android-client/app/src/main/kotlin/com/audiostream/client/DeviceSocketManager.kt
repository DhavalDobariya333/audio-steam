package com.audiostream.client

import kotlinx.coroutines.*
import okhttp3.*
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DeviceSocketManager.kt — 2-Way Persistent WebSocket Connection Manager (WhatsApp/FB Style).
 *
 * Keeps a continuous, low-power TCP WebSocket connection open to the server:
 *   - Receives server commands (START, STOP, SCREENSHOT_NOW) instantly with 0ms delay
 *   - Sends automated command acknowledgments
 *   - Streams real-time telemetry (battery, free storage, audio routing)
 *   - Auto-reconnects with exponential backoff on network drop or reconnect
 */
class DeviceSocketManager(
    private val serverUrl: String,
    private val clientId: String,
    private val onCommandReceived: (command: String, startTime: String, stopTime: String, intervalHours: Int, payload: JSONObject) -> Unit,
    private val onLog: (String) -> Unit,
    private val onConnectionStateChanged: (connected: Boolean) -> Unit,
    private val onTelemetryFileAck: ((filename: String, status: String) -> Unit)? = null,
    private val onSimEventAck: ((eventId: String, status: String) -> Unit)? = null,
    private val isNetworkAvailable: () -> Boolean = { true }
) {
    private var currentServerUrl: String = serverUrl
    private val isRunning = AtomicBoolean(false)
    private val isConnected = AtomicBoolean(false)
    private var webSocket: WebSocket? = null

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val commandExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private var reconnectJob: Job? = null
    @Volatile
    private var reconnectAttempt = 0

    private val httpClient: OkHttpClient by lazy {
        HttpClientProvider.base.newBuilder()
            .pingInterval(55, TimeUnit.SECONDS) // Under 60s proxy timeout while letting mobile radio sleep
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS) // Infinite read timeout for WebSockets
            .build()
    }

    fun start() {
        if (isRunning.getAndSet(true)) return
        onLog("⚡ Starting real-time WebSocket manager...")
        if (isNetworkAvailable()) {
            connect()
        } else {
            onLog("Offline: Deferring WebSocket connect until network returns")
        }
    }

    fun notifyNetworkAvailable() {
        if (!isRunning.get() || isConnected.get()) return
        reconnectAttempt = 0
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            connect()
        }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        reconnectJob?.cancel()
        try {
            webSocket?.close(1000, "Service stopped")
        } catch (e: Exception) {}
        webSocket = null
        isConnected.set(false)
        commandExecutor.shutdownNow()
        scope.cancel()
        onLog("WebSocket manager stopped")
    }

    fun updateServerUrl(newUrl: String) {
        val trimmed = newUrl.trim()
        if (trimmed.isEmpty() || trimmed == currentServerUrl) return
        currentServerUrl = trimmed
        onLog("DeviceSocketManager server URL updated to: $trimmed")
        if (isRunning.get()) {
            reconnectJob?.cancel()
            try {
                webSocket?.close(1000, "Server URL changed")
            } catch (e: Exception) {}
            webSocket = null
            isConnected.set(false)
            onConnectionStateChanged(false)
            connect()
        }
    }

    private fun getWebSocketUrl(): String {
        val cleanUrl = currentServerUrl.trimEnd('/')
        val wsBase = if (cleanUrl.startsWith("https://", ignoreCase = true)) {
            "wss://" + cleanUrl.substring(8)
        } else if (cleanUrl.startsWith("http://", ignoreCase = true)) {
            "ws://" + cleanUrl.substring(7)
        } else if (cleanUrl.startsWith("wss://", ignoreCase = true) || cleanUrl.startsWith("ws://", ignoreCase = true)) {
            cleanUrl
        } else {
            "ws://$cleanUrl"
        }

        val encodedId = try {
            URLEncoder.encode(clientId, "UTF-8")
        } catch (e: Exception) {
            clientId
        }

        return "$wsBase/ws/device?client_id=$encodedId"
    }

    private fun connect() {
        if (!isRunning.get()) return

        val wsUrl = getWebSocketUrl()
        onLog("Connecting WebSocket: $wsUrl")

        val request = try {
            Request.Builder().url(wsUrl).build()
        } catch (e: Exception) {
            onLog("Invalid WebSocket URL ($wsUrl): ${e.message}")
            scheduleReconnect()
            return
        }

        try {
            webSocket?.close(1000, "Replaced by new connection")
        } catch (_: Exception) {}

        val nextSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (ws !== webSocket) {
                    try { ws.close(1000, "Stale socket") } catch (_: Exception) {}
                    return
                }
                isConnected.set(true)
                reconnectAttempt = 0 // Reset backoff
                onLog("✓ WebSocket connected to server (Live 2-way link active)")

                // Send registration payload FIRST so server binds client_id before telemetry/uploads
                val registerPayload = JSONObject().apply {
                    put("type", "register")
                    put("client_id", clientId)
                    put("model", android.os.Build.MODEL)
                    put("manufacturer", android.os.Build.MANUFACTURER)
                    put("os", "Android ${android.os.Build.VERSION.RELEASE}")
                }.toString()
                ws.send(registerPayload)
                onConnectionStateChanged(true)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (ws !== webSocket) return
                handleIncomingMessage(ws, text)
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                onLog("WebSocket closing: $code / $reason")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (ws !== webSocket) return
                isConnected.set(false)
                onConnectionStateChanged(false)
                onLog("WebSocket closed: $reason")
                scheduleReconnect()
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (ws !== webSocket) return
                isConnected.set(false)
                onConnectionStateChanged(false)
                onLog("WebSocket failure: ${t.message}")
                scheduleReconnect()
            }
        })
        webSocket = nextSocket
    }

    private fun handleIncomingMessage(ws: WebSocket, text: String) {
        try {
            val json = JSONObject(text)
            val type = json.optString("type", "")

            when (type) {
                "command" -> {
                    val command = json.optString("command", "NONE")
                    val startTime = json.optString("start_time", "")
                    val stopTime = json.optString("stop_time", "")
                    val intervalHours = json.optInt("interval_hours", 2)

                    onLog("⚡ Instant command received via WebSocket: $command")

                    // Dispatch FIFO off OkHttp's WebSocketReader thread so mic/service calls cannot stall/fail the socket
                    commandExecutor.execute {
                        try {
                            onCommandReceived(command, startTime, stopTime, intervalHours, json)
                        } catch (cmdErr: Exception) {
                            onLog("⚠️ Error executing command $command: ${cmdErr.message}")
                        }
                        try {
                            val ackPayload = JSONObject().apply {
                                put("type", "command_ack")
                                put("client_id", clientId)
                                put("command", command)
                            }.toString()
                            ws.send(ackPayload)
                        } catch (_: Exception) {}
                    }
                }

                "connected" -> {
                    onLog("Server confirmed WebSocket registration")
                }

                "pong" -> {
                    // Server responded to heartbeat
                }

                "telemetry_file_ack" -> {
                    val filename = json.optString("filename", "")
                    val status = json.optString("status", "")
                    if (filename.isNotEmpty()) {
                        onTelemetryFileAck?.invoke(filename, status)
                    }
                }

                "sim_event_ack" -> {
                    val eventId = json.optString("event_id", "")
                    val status = json.optString("status", "")
                    if (eventId.isNotEmpty()) {
                        onSimEventAck?.invoke(eventId, status)
                    }
                }

                else -> {
                    // Check if a direct command was sent without a "type" wrapper
                    val command = json.optString("command", "")
                    if (command.isNotEmpty()) {
                        onLog("⚡ Direct command received: $command")
                        val sTime = json.optString("start_time", "")
                        val eTime = json.optString("stop_time", "")
                        val intervalH = json.optInt("interval_hours", 2)
                        commandExecutor.execute {
                            try {
                                onCommandReceived(command, sTime, eTime, intervalH, json)
                            } catch (cmdErr: Exception) {
                                onLog("⚠️ Error executing direct command $command: ${cmdErr.message}")
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            onLog("Error handling WebSocket message: ${e.message}")
        }
    }

    private fun scheduleReconnect() {
        if (!isRunning.get()) return
        if (!isNetworkAvailable()) {
            onLog("Offline: WebSocket reconnect paused until network returns")
            return
        }

        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnectAttempt++
            val delayMs = TelemetrySyncPolicy.computeBackoffDelayMs(reconnectAttempt, 2_000L, 120_000L)
            onLog("Reconnecting WebSocket in ${delayMs / 1000}s...")
            delay(delayMs)
            if (isRunning.get() && isNetworkAvailable()) {
                connect()
            }
        }
    }

    /**
     * Send real-time telemetry over the live socket.
     */
    fun sendTelemetry(
        batteryPct: Int,
        storageMb: Long,
        route: String,
        screenOn: Boolean = false,
        isUnlocked: Boolean = false,
        powerSource: String = "CBAT",
        ringerMode: String = "RN",
        isSpeech: Boolean = false,
        audioDb: Int = 0,
        batteryTemp: Int = 0,
        isMoving: Boolean = false,
        posture: String = "OPEN",
        callApp: String = "Idle",
        callPkg: String = "",
        callCode: String = "AIDLE",
        ecoMode: Boolean = false,
        noiseSuppression: Boolean = false,
        dnd: Boolean = false,
        dndMode: String = "OFF",
        isVibrating: Boolean = false,
        netOn: Boolean = true,
        netType: String = "ON",
        mainRecording: Boolean = false,
        hiddenRecording: Boolean = false,
        hiddenArmed: Boolean = hiddenRecording,
        micRetrying: Boolean = false,
        lastMainBtn: String = "NONE",
        lastMainBtnAt: Long = 0L,
        lastStopSource: String = "NONE",
        lastStopReason: String = "",
        lastStopAt: Long = 0L,
        autoStopped: Boolean = false,
        controlComparison: String = ""
    ) {
        if (!isConnected.get()) return
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "telemetry")
                    put("client_id", clientId)
                    put("battery", batteryPct)
                    put("storage_mb", storageMb)
                    put("audio_route", route)
                    put("power_source", powerSource)
                    put("eco_mode", ecoMode)
                    put("noise_suppression", noiseSuppression)
                    put("is_speech", isSpeech)
                    put("audio_db", audioDb)
                    put("dnd", dnd)
                    put("dnd_mode", dndMode)
                    put("vibrator", isVibrating)
                    put("net_on", netOn)
                    put("net_type", netType)
                    put("screen_on", screenOn)
                    put("is_unlocked", isUnlocked)
                    put("ringer_mode", ringerMode)
                    put("battery_temp", batteryTemp)
                    put("is_moving", isMoving)
                    put("posture", posture)
                    put("call_app", callApp)
                    put("call_pkg", callPkg)
                    put("call_code", callCode)
                    put("main_recording", mainRecording)
                    put("hidden_recording", hiddenRecording)
                    put("hidden_armed", hiddenArmed)
                    put("mic_retrying", micRetrying)
                    put("last_main_btn", lastMainBtn)
                    put("last_main_btn_at", lastMainBtnAt)
                    put("last_stop_source", lastStopSource)
                    put("last_stop_reason", lastStopReason)
                    put("last_stop_at", lastStopAt)
                    put("auto_stopped", autoStopped)
                    put("control_comparison", controlComparison)
                }.toString()
                webSocket?.send(payload)
            } catch (e: Exception) {}
        }
    }

    /**
     * Send recording status update over socket.
     */
    fun sendStatus(status: String) {
        if (!isConnected.get()) return
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", "status_update")
                    put("client_id", clientId)
                    put("status", status)
                }.toString()
                webSocket?.send(payload)
            } catch (e: Exception) {}
        }
    }

    /**
     * Send arbitrary custom event over socket.
     */
    fun sendEvent(eventType: String, extraData: Map<String, Any> = emptyMap()) {
        if (!isConnected.get()) return
        scope.launch {
            try {
                val payload = JSONObject().apply {
                    put("type", eventType)
                    put("client_id", clientId)
                    put("timestamp", System.currentTimeMillis())
                    extraData.forEach { (k, v) -> put(k, v) }
                }.toString()
                webSocket?.send(payload)
            } catch (e: Exception) {}
        }
    }

    /**
     * Upload a compressed offline telemetry archive (.txt.gz) over the active WebSocket session.
     */
    fun sendTelemetryFile(filename: String, dataBytes: ByteArray, sessionId: String? = null): Boolean {
        if (!isConnected.get() || dataBytes.isEmpty()) return false
        val ws = webSocket ?: return false
        return try {
            val encoded = android.util.Base64.encodeToString(dataBytes, android.util.Base64.NO_WRAP)
            val payload = JSONObject().apply {
                put("type", "telemetry_file_upload")
                put("client_id", clientId)
                put("filename", filename)
                put("data_b64", encoded)
                if (!sessionId.isNullOrBlank()) {
                    put("session_id", sessionId)
                }
            }.toString()
            ws.send(payload)
        } catch (e: Exception) {
            onLog("Error sending telemetry file over WebSocket ($filename): ${e.message}")
            false
        }
    }

    /**
     * Send an inline notification chat reply back to the server over WebSocket.
     * Returns true if queued onto the active socket, false if offline.
     */
    fun sendChatReply(messageId: String, text: String, sender: String = clientId): Boolean {
        if (!isConnected.get() || text.isBlank()) return false
        val ws = webSocket ?: return false
        return try {
            val payload = JSONObject().apply {
                put("type", "chat_reply")
                put("client_id", clientId)
                put("message_id", messageId)
                put("sender", sender)
                put("text", text)
                put("timestamp", System.currentTimeMillis())
            }.toString()
            ws.send(payload)
        } catch (e: Exception) {
            onLog("Error sending chat reply over WebSocket: ${e.message}")
            false
        }
    }

    /**
     * Send a queued SIM eject/insert/replace event over the active WebSocket session.
     * Returns true if queued onto the open socket, false otherwise.
     */
    fun sendSimEvent(eventJson: JSONObject): Boolean {
        if (!isConnected.get()) return false
        val ws = webSocket ?: return false
        return try {
            val payload = JSONObject(eventJson.toString()).apply {
                put("type", "sim_event")
                put("client_id", clientId)
            }.toString()
            ws.send(payload)
        } catch (e: Exception) {
            onLog("Error sending SIM event over WebSocket: ${e.message}")
            false
        }
    }

    /**
     * Send the device's current SIM slot snapshot over the active WebSocket session.
     */
    fun sendSimSnapshot(snapshotJson: JSONObject): Boolean {
        if (!isConnected.get()) return false
        val ws = webSocket ?: return false
        return try {
            val payload = JSONObject(snapshotJson.toString()).apply {
                put("type", "sim_snapshot")
                put("client_id", clientId)
            }.toString()
            ws.send(payload)
        } catch (_: Exception) {
            false
        }
    }

    fun isConnected(): Boolean = isConnected.get()
}
