package com.audiostream.client

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat

/**
 * Receives inline replies submitted from the Android notification shade
 * and forwards them to AudioRecordService to send over WebSocket / HTTP.
 */
class ChatReplyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_REPLY = "com.audiostream.client.ACTION_CHAT_REPLY"
        const val EXTRA_REPLY_TO_ID = "reply_to_id"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_REPLY) return
        val remoteInput = RemoteInput.getResultsFromIntent(intent) ?: return
        val replyText = remoteInput.getCharSequence(NotificationChatHelper.KEY_TEXT_REPLY)?.toString()?.trim()
            .orEmpty()
        if (replyText.isEmpty()) return

        // Update the MessagingStyle notification right away so Android clears the spinner
        NotificationChatHelper.appendLocalReply(context, replyText)

        val prefs = context.getSharedPreferences("AudioMonitorPrefs", Context.MODE_PRIVATE)
        val savedUrl = prefs.getString("server_url", RemoteConfigManager.DEFAULT_SERVER_URL)
            ?: RemoteConfigManager.DEFAULT_SERVER_URL

        val svcIntent = Intent(context, AudioRecordService::class.java).apply {
            action = AudioRecordService.ACTION_SEND_CHAT_REPLY
            putExtra(AudioRecordService.EXTRA_MESSAGE, replyText)
            putExtra(AudioRecordService.EXTRA_SERVER_URL, savedUrl)
        }
        try {
            ContextCompat.startForegroundService(context, svcIntent)
        } catch (_: Exception) {
            try {
                context.startService(svcIntent)
            } catch (_: Exception) {}
        }
    }
}
