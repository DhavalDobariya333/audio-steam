package com.audiostream.chat

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput

object ChatNotificationHelper {
    const val CHANNEL_KEEP_ALIVE = "chat_keep_alive"
    const val CHANNEL_MESSAGES = "chat_messages"
    const val SERVICE_NOTIFICATION_ID = 4100
    const val KEY_TEXT_REPLY = "key_quickchat_reply"
    private const val MAX_HISTORY = 10

    private data class Entry(val sender: String, val text: String, val tsMs: Long, val isSelf: Boolean)
    private val histories = mutableMapOf<String, ArrayDeque<Entry>>()

    fun ensureChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = context.getSystemService(NotificationManager::class.java) ?: return
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_KEEP_ALIVE,
                    "Chat connection",
                    NotificationManager.IMPORTANCE_MIN
                ).apply {
                    description = "Keeps real-time messages connected"
                    setShowBadge(false)
                }
            )
            mgr.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_MESSAGES,
                    "Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Incoming chat messages"
                    enableVibration(true)
                    setShowBadge(true)
                }
            )
        }
    }

    fun buildKeepAliveNotification(context: Context): android.app.Notification {
        ensureChannels(context)
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, AuthActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(context, CHANNEL_KEEP_ALIVE)
            .setSmallIcon(R.drawable.ic_chat_launcher)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText("Connected")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openIntent)
            .build()
    }

    @Synchronized
    fun showIncomingMessage(context: Context, clientId: String, sender: String, text: String) {
        ensureChannels(context)
        val cleanSender = sender.trim().ifBlank { if (BuildConfig.IS_ADMIN) "Client" else "Support" }
        val q = histories.getOrPut(clientId) { ArrayDeque() }
        q.addLast(Entry(cleanSender, text, System.currentTimeMillis(), false))
        while (q.size > MAX_HISTORY) q.removeFirst()
        render(context, clientId, cleanSender, q)
    }

    @Synchronized
    fun appendLocalReply(context: Context, clientId: String, sender: String, text: String) {
        val q = histories.getOrPut(clientId) { ArrayDeque() }
        q.addLast(Entry("You", text, System.currentTimeMillis(), true))
        while (q.size > MAX_HISTORY) q.removeFirst()
        render(context, clientId, sender, q)
    }

    @Synchronized
    fun clearConversation(context: Context, clientId: String) {
        histories.remove(clientId)
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        mgr.cancel(notificationIdFor(clientId))
    }

    private fun notificationIdFor(clientId: String): Int =
        4200 + (clientId.hashCode() and 0x0FFF)

    private fun render(context: Context, clientId: String, title: String, entries: ArrayDeque<Entry>) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        val notifId = notificationIdFor(clientId)
        val self = Person.Builder().setName("You").build()
        val style = NotificationCompat.MessagingStyle(self).setConversationTitle(title)
        for (e in entries) {
            val p = if (e.isSelf) self else Person.Builder().setName(e.sender).build()
            style.addMessage(e.text, e.tsMs, p)
        }

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY).setLabel("Reply…").build()
        val replyIntent = Intent(context, ChatReplyReceiver::class.java).apply {
            action = ChatReplyReceiver.ACTION_REPLY
            putExtra(ChatReplyReceiver.EXTRA_CLIENT_ID, clientId)
            putExtra(ChatReplyReceiver.EXTRA_SENDER_NAME, title)
        }
        val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val replyPi = PendingIntent.getBroadcast(context, notifId, replyIntent, replyFlags)

        val markReadIntent = Intent(context, ChatReplyReceiver::class.java).apply {
            action = ChatReplyReceiver.ACTION_MARK_READ
            putExtra(ChatReplyReceiver.EXTRA_CLIENT_ID, clientId)
        }
        val markReadPi = PendingIntent.getBroadcast(
            context,
            notifId + 5000,
            markReadIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openIntent = Intent(context, ChatActivity::class.java).apply {
            putExtra(ChatActivity.EXTRA_CLIENT_ID, clientId)
            putExtra(ChatActivity.EXTRA_TITLE, title)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPi = PendingIntent.getActivity(
            context,
            notifId + 10000,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notif = NotificationCompat.Builder(context, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_chat_launcher)
            .setStyle(style)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openPi)
            .setAutoCancel(true)
            .addAction(
                NotificationCompat.Action.Builder(android.R.drawable.ic_menu_send, "Reply", replyPi)
                    .addRemoteInput(remoteInput)
                    .setAllowGeneratedReplies(true)
                    .build()
            )
            .addAction(0, "Mark read", markReadPi)
            .build()

        try {
            mgr.notify(notifId, notif)
        } catch (_: SecurityException) {}
    }
}
