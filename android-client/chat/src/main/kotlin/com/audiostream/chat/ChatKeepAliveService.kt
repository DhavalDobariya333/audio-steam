package com.audiostream.chat

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import org.json.JSONObject

class ChatKeepAliveService : Service(), ChatSocketManager.Listener {
    companion object {
        fun start(context: Context) {
            if (!ChatPrefs.isLoggedIn(context)) return
            val intent = Intent(context, ChatKeepAliveService::class.java)
            try {
                ContextCompat.startForegroundService(context, intent)
            } catch (_: Exception) {
                try { context.startService(intent) } catch (_: Exception) {}
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ChatKeepAliveService::class.java))
        }
    }

    override fun onCreate() {
        super.onCreate()
        val notif = ChatNotificationHelper.buildKeepAliveNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                ChatNotificationHelper.SERVICE_NOTIFICATION_ID,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(ChatNotificationHelper.SERVICE_NOTIFICATION_ID, notif)
        }
        ChatSocketManager.addListener(this)
        ChatSocketManager.start(this)
        WebRtcCallManager.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!ChatPrefs.isLoggedIn(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        ChatSocketManager.start(this)
        return START_STICKY
    }

    override fun onEvent(type: String, json: JSONObject) {
        if (type != "new_message") return
        val msgObj = json.optJSONObject("message") ?: return
        val msg = ChatMessage.fromJson(msgObj)
        if (msg.isMine(BuildConfig.IS_ADMIN) || msg.isDeleted) return

        // Suppress notification if user is already viewing this exact chat screen
        val activeId = ChatSocketManager.getActiveChatClientId()
        if (activeId.isNotBlank() && (!BuildConfig.IS_ADMIN || activeId == msg.clientId)) {
            return
        }
        val sender = if (BuildConfig.IS_ADMIN) msg.sender.ifBlank { "Client" } else getString(R.string.support_name)
        ChatNotificationHelper.showIncomingMessage(this, msg.clientId, sender, msg.text)
    }

    override fun onDestroy() {
        ChatSocketManager.removeListener(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
