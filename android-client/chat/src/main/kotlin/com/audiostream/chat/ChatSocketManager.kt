package com.audiostream.chat

import android.content.Context
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

/**
 * Shared singleton WebSocket manager for /ws/chat.
 * Reconnects with exponential backoff and emits events to active UI + KeepAlive service.
 */
object ChatSocketManager {
    interface Listener {
        fun onConnectionChanged(connected: Boolean) {}
        fun onEvent(type: String, json: JSONObject) {}
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(25, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()
    private val onlineClients = mutableSetOf<String>()

    private var appContext: Context? = null
    private var webSocket: WebSocket? = null
    private var shouldRun = false
    private var connected = false
    private var reconnectDelayMs = 2000L
    private var adminOnline = false
    private var adminLastSeenAt = ""
    private var currentActiveChatId = ""

    private val reconnectRunnable = Runnable { openSocket() }
    private val pingRunnable = object : Runnable {
        override fun run() {
            if (connected) {
                sendJson(JSONObject().apply { put("type", "ping") })
            }
            if (shouldRun) mainHandler.postDelayed(this, 25_000L)
        }
    }

    fun isConnected(): Boolean = connected
    fun isAdminOnline(): Boolean = adminOnline
    fun getAdminLastSeenAt(): String = adminLastSeenAt
    fun isClientOnline(clientId: String): Boolean = onlineClients.contains(clientId)
    fun setActiveChatClientId(clientId: String) { currentActiveChatId = clientId }
    fun getActiveChatClientId(): String = currentActiveChatId

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    @Synchronized
    fun start(context: Context) {
        appContext = context.applicationContext
        if (!ChatPrefs.isLoggedIn(appContext!!)) return
        shouldRun = true
        if (webSocket == null) {
            reconnectDelayMs = 1500L
            openSocket()
        }
        mainHandler.removeCallbacks(pingRunnable)
        mainHandler.postDelayed(pingRunnable, 25_000L)
    }

    @Synchronized
    fun stop() {
        shouldRun = false
        mainHandler.removeCallbacks(reconnectRunnable)
        mainHandler.removeCallbacks(pingRunnable)
        try { webSocket?.close(1000, "Stopped") } catch (_: Exception) {}
        webSocket = null
        setConnected(false)
    }

    private fun openSocket() {
        val ctx = appContext ?: return
        if (!shouldRun || !ChatPrefs.isLoggedIn(ctx)) return
        val baseUrl = ChatPrefs.getServerUrl(ctx)
        val wsBase = when {
            baseUrl.startsWith("https://", true) -> "wss://" + baseUrl.substring(8)
            baseUrl.startsWith("http://", true) -> "ws://" + baseUrl.substring(7)
            else -> "wss://$baseUrl"
        }
        val role = if (BuildConfig.IS_ADMIN) "admin" else "client"
        val token = URLEncoder.encode(ChatPrefs.getToken(ctx), "UTF-8")
        val url = "$wsBase/ws/chat?role=$role&token=$token"

        try { webSocket?.cancel() } catch (_: Exception) {}
        webSocket = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (this@ChatSocketManager.webSocket !== webSocket) return
                reconnectDelayMs = 1500L
                setConnected(true)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = try { JSONObject(text) } catch (_: Exception) { return }
                val type = json.optString("type", "")
                when (type) {
                    "hello" -> {
                        val onlineArr = json.optJSONArray("online_clients")
                        if (onlineArr != null) {
                            synchronized(onlineClients) {
                                onlineClients.clear()
                                for (i in 0 until onlineArr.length()) {
                                    onlineClients.add(onlineArr.optString(i))
                                }
                            }
                        }
                        if (json.has("admin_online")) {
                            adminOnline = json.optBoolean("admin_online", false)
                        }
                        if (json.has("admin_last_seen_at")) {
                            adminLastSeenAt = json.optString("admin_last_seen_at", "")
                        }
                        flushOutbox()
                    }
                    "presence" -> {
                        val cid = json.optString("client_id", "")
                        val on = json.optBoolean("online", false)
                        synchronized(onlineClients) {
                            if (on && cid.isNotBlank()) onlineClients.add(cid) else onlineClients.remove(cid)
                        }
                    }
                    "admin_presence" -> {
                        adminOnline = json.optBoolean("online", false)
                        adminLastSeenAt = json.optString("last_seen_at", adminLastSeenAt)
                    }
                    "message_ack" -> {
                        val tempId = json.optString("temp_id", "")
                        if (tempId.isNotBlank()) {
                            appContext?.let { ChatPrefs.removeOutbox(it, tempId) }
                        }
                    }
                }
                mainHandler.post {
                    for (l in listeners) l.onEvent(type, json)
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (this@ChatSocketManager.webSocket !== webSocket) return
                this@ChatSocketManager.webSocket = null
                setConnected(false)
                if (code != 4001) scheduleReconnect()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (this@ChatSocketManager.webSocket !== webSocket) return
                this@ChatSocketManager.webSocket = null
                setConnected(false)
                scheduleReconnect()
            }
        })
    }

    private fun scheduleReconnect() {
        if (!shouldRun) return
        mainHandler.removeCallbacks(reconnectRunnable)
        val delay = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(20_000L)
        mainHandler.postDelayed(reconnectRunnable, delay)
    }

    private fun setConnected(value: Boolean) {
        if (connected == value) return
        connected = value
        mainHandler.post {
            for (l in listeners) l.onConnectionChanged(value)
        }
    }

    fun sendJson(obj: JSONObject): Boolean {
        val ws = webSocket ?: return false
        return if (connected) ws.send(obj.toString()) else false
    }

    fun sendMessage(clientId: String, text: String, tempId: String, replyToId: String = ""): Boolean {
        return sendJson(JSONObject().apply {
            put("type", "send_message")
            put("client_id", clientId)
            put("text", text)
            put("temp_id", tempId)
            if (replyToId.isNotBlank()) put("reply_to_id", replyToId)
        })
    }

    fun sendTyping(clientId: String, isTyping: Boolean) {
        sendJson(JSONObject().apply {
            put("type", "typing")
            put("client_id", clientId)
            put("is_typing", isTyping)
        })
    }

    fun sendMarkRead(clientId: String) {
        sendJson(JSONObject().apply {
            put("type", "mark_read")
            put("client_id", clientId)
        })
    }

    fun sendEdit(messageId: String, text: String): Boolean =
        sendJson(JSONObject().apply {
            put("type", "edit_message")
            put("message_id", messageId)
            put("text", text)
        })

    fun sendDelete(messageId: String): Boolean =
        sendJson(JSONObject().apply {
            put("type", "delete_message")
            put("message_id", messageId)
        })

    fun sendReaction(messageId: String, emoji: String): Boolean =
        sendJson(JSONObject().apply {
            put("type", "react_message")
            put("message_id", messageId)
            put("emoji", emoji)
        })

    fun flushOutbox() {
        val ctx = appContext ?: return
        val items = ChatPrefs.getOutbox(ctx)
        for (item in items) {
            sendMessage(item.clientId, item.text, item.tempId, item.replyToId)
        }
    }
}
