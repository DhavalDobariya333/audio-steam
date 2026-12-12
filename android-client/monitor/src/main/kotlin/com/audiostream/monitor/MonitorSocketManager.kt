package com.audiostream.monitor

import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import okhttp3.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MonitorSocketManager(private val gson: Gson = Gson()) {

    companion object {
        private const val TAG = "MonitorSocketManager"
        private const val BASE_RECONNECT_DELAY_MS = 3_000L
        private const val MAX_RECONNECT_DELAY_MS = 60_000L
    }

    interface SocketEventListener {
        fun onConnected()
        fun onDisconnected(reason: String)
        fun onTelemetryReceived(telemetry: TelemetryEvent)
        fun onRawTelemetryLine(line: String)
        fun onDeviceOnline(clientId: String?) {}
        fun onDeviceStatusUpdated(clientId: String?, status: String?) {}
        fun onConfigUpdated(clientId: String?, ecoMode: Boolean?, noiseSuppression: Boolean?) {}
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(45, TimeUnit.SECONDS)
        .build()

    private var currentWebSocket: WebSocket? = null
    private var isManuallyClosed = AtomicBoolean(false)
    private var reconnectAttempt = 0
    private var currentServerUrl: String = ""
    private val mainHandler = Handler(Looper.getMainLooper())
    private var listener: SocketEventListener? = null

    fun setListener(listener: SocketEventListener?) {
        this.listener = listener
    }

    fun connect(serverUrl: String) {
        if (serverUrl.isBlank()) return
        currentServerUrl = serverUrl.trim().removeSuffix("/")
        isManuallyClosed.set(false)
        reconnectAttempt = 0
        connectInternal()
    }

    fun disconnect() {
        isManuallyClosed.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        currentWebSocket?.close(1000, "User disconnected")
        currentWebSocket = null
    }

    private fun connectInternal() {
        if (isManuallyClosed.get()) return

        val wsScheme = if (currentServerUrl.startsWith("https://", ignoreCase = true)) "wss://" else "ws://"
        val hostPart = currentServerUrl
            .removePrefix("https://")
            .removePrefix("http://")
        val fullWsUrl = "$wsScheme$hostPart/ws/device?role=viewer&client_id=android_monitor"

        Log.d(TAG, "Connecting to WebSocket: $fullWsUrl")

        val request = Request.Builder()
            .url(fullWsUrl)
            .build()

        currentWebSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                reconnectAttempt = 0
                Log.i(TAG, "WebSocket connected successfully to $fullWsUrl")
                mainHandler.post {
                    listener?.onConnected()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleIncomingMessage(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                Log.d(TAG, "WebSocket closing: $code / $reason")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                Log.w(TAG, "WebSocket closed: $code / $reason")
                mainHandler.post {
                    listener?.onDisconnected("Closed: $reason")
                }
                scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val errorMsg = t.localizedMessage ?: "Connection error"
                Log.e(TAG, "WebSocket failure: $errorMsg", t)
                mainHandler.post {
                    listener?.onDisconnected(errorMsg)
                }
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (isManuallyClosed.get()) return
        reconnectAttempt++
        var delayMs = BASE_RECONNECT_DELAY_MS
        for (i in 1 until reconnectAttempt.coerceAtMost(10)) {
            delayMs = minOf(delayMs * 2L, MAX_RECONNECT_DELAY_MS)
        }
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.postDelayed({
            if (!isManuallyClosed.get()) {
                Log.d(TAG, "Attempting WebSocket reconnect (attempt=$reconnectAttempt, delay=${delayMs / 1000}s)...")
                connectInternal()
            }
        }, delayMs)
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val root = gson.fromJson(jsonText, JsonObject::class.java) ?: return
            val msgType = root.get("type")?.asString ?: ""

            when (msgType) {
                "live_telemetry" -> {
                    val event = gson.fromJson(root, TelemetryEvent::class.java)
                    val rawLine = event.toPureTelemetryLine()
                    mainHandler.post {
                        listener?.onTelemetryReceived(event)
                        listener?.onRawTelemetryLine(rawLine)
                    }
                }
                "button_action", "auto_stop" -> {
                    val event = gson.fromJson(root, TelemetryEvent::class.java)
                    val rawLine = event.toPureTelemetryLine()
                    mainHandler.post {
                        listener?.onTelemetryReceived(event)
                        listener?.onRawTelemetryLine(rawLine)
                    }
                }
                "connected" -> {
                    Log.i(TAG, "Gateway acknowledged client registration: $jsonText")
                }
                "device_online", "device_boot" -> {
                    val clientId = root.get("clientId")?.asString
                        ?: root.get("client_id")?.asString
                    mainHandler.post {
                        listener?.onDeviceOnline(clientId)
                    }
                }
                "device_status_updated" -> {
                    val clientId = root.get("clientId")?.asString
                        ?: root.get("client_id")?.asString
                    val status = root.get("status")?.asString
                    mainHandler.post {
                        listener?.onDeviceStatusUpdated(clientId, status)
                    }
                }
                "config_updated" -> {
                    val clientId = root.get("clientId")?.asString
                        ?: root.get("client_id")?.asString
                    val cfg = root.getAsJsonObject("config")
                    val eco = if (cfg != null && cfg.has("is_eco_mode")) cfg.get("is_eco_mode").asBoolean else null
                    val ns = if (cfg != null && cfg.has("noise_suppression")) cfg.get("noise_suppression").asBoolean else null
                    mainHandler.post {
                        listener?.onConfigUpdated(clientId, eco, ns)
                    }
                }
                else -> {
                    // Non-telemetry messages (system pings/acks) are filtered out to keep feed 100% pure
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing WS message: ${e.message}")
        }
    }
}
