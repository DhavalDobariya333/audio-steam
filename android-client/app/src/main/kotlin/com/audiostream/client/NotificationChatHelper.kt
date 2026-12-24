package com.audiostream.client

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput

/**
 * Displays a separate messaging notification supporting inline replies directly
 * from the Android notification shade (MessagingStyle + RemoteInput).
 */
object NotificationChatHelper {
    const val CHANNEL_ID = "chat_messages_channel"
    const val NOTIFICATION_ID = 2001
    const val KEY_TEXT_REPLY = "key_chat_reply"
    private const val MAX_HISTORY = 12

    private data class ChatEntry(
        val sender: String,
        val text: String,
        val timestampMs: Long,
        val isSelf: Boolean
    )

    private val history = ArrayDeque<ChatEntry>()
    private var lastSenderName: String = "Support"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Messages",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Direct messages and quick replies"
                enableVibration(true)
                setShowBadge(true)
            }
            val manager = context.getSystemService(NotificationManager::class.java)
            manager?.createNotificationChannel(channel)
        }
    }

    @Synchronized
    fun showIncomingMessage(context: Context, sender: String, text: String, messageId: String = "") {
        val cleanSender = sender.trim().ifBlank { "Support" }
        lastSenderName = cleanSender
        history.addLast(
            ChatEntry(
                sender = cleanSender,
                text = text,
                timestampMs = System.currentTimeMillis(),
                isSelf = false
            )
        )
        while (history.size > MAX_HISTORY) history.removeFirst()
        renderNotification(context, cleanSender, messageId)
    }

    @Synchronized
    fun appendLocalReply(context: Context, text: String) {
        history.addLast(
            ChatEntry(
                sender = "You",
                text = text,
                timestampMs = System.currentTimeMillis(),
                isSelf = true
            )
        )
        while (history.size > MAX_HISTORY) history.removeFirst()
        renderNotification(context, lastSenderName, "")
    }

    private fun renderNotification(context: Context, title: String, messageId: String) {
        ensureChannel(context)
        val manager = context.getSystemService(NotificationManager::class.java) ?: return

        val selfPerson = Person.Builder().setName("You").build()
        val style = NotificationCompat.MessagingStyle(selfPerson)
            .setConversationTitle(title)

        for (entry in history) {
            val author = if (entry.isSelf) {
                selfPerson
            } else {
                Person.Builder().setName(entry.sender).build()
            }
            style.addMessage(entry.text, entry.timestampMs, author)
        }

        val remoteInput = RemoteInput.Builder(KEY_TEXT_REPLY)
            .setLabel("Reply...")
            .build()

        val replyIntent = Intent(context, ChatReplyReceiver::class.java).apply {
            action = ChatReplyReceiver.ACTION_REPLY
            if (messageId.isNotBlank()) {
                putExtra(ChatReplyReceiver.EXTRA_REPLY_TO_ID, messageId)
            }
        }
        val replyFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val replyPendingIntent = PendingIntent.getBroadcast(
            context,
            NOTIFICATION_ID,
            replyIntent,
            replyFlags
        )

        val replyAction = NotificationCompat.Action.Builder(
            android.R.drawable.ic_menu_send,
            "Reply",
            replyPendingIntent
        )
            .addRemoteInput(remoteInput)
            .setAllowGeneratedReplies(true)
            .build()

        val openAppIntent = PendingIntent.getActivity(
            context,
            NOTIFICATION_ID + 1,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_email)
            .setStyle(style)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openAppIntent)
            .addAction(replyAction)
            .setAutoCancel(true)
            .build()

        try {
            manager.notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // POST_NOTIFICATIONS not granted
        }
    }
}
