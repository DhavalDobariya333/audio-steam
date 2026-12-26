package com.audiostream.chat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.UUID

class ChatReplyReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_REPLY = "com.audiostream.chat.ACTION_REPLY"
        const val ACTION_MARK_READ = "com.audiostream.chat.ACTION_MARK_READ"
        const val EXTRA_CLIENT_ID = "client_id"
        const val EXTRA_SENDER_NAME = "sender_name"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val clientId = intent.getStringExtra(EXTRA_CLIENT_ID).orEmpty()
        val sender = intent.getStringExtra(EXTRA_SENDER_NAME).orEmpty().ifBlank { "Support" }
        val api = ChatApiClient()
        val baseUrl = ChatPrefs.getServerUrl(context)
        val token = ChatPrefs.getToken(context)
        if (token.isBlank()) return

        when (intent.action) {
            ACTION_MARK_READ -> {
                ChatNotificationHelper.clearConversation(context, clientId)
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        api.markRead(baseUrl, token, clientId)
                    } finally {
                        pending.finish()
                    }
                }
            }
            ACTION_REPLY -> {
                val results = RemoteInput.getResultsFromIntent(intent) ?: return
                val text = results.getCharSequence(ChatNotificationHelper.KEY_TEXT_REPLY)?.toString()?.trim().orEmpty()
                if (text.isEmpty()) return

                ChatNotificationHelper.appendLocalReply(context, clientId, sender, text)
                val tempId = "tmp_${UUID.randomUUID()}"
                val sentViaSocket = ChatSocketManager.sendMessage(clientId, text, tempId)
                if (!sentViaSocket) {
                    val pending = goAsync()
                    CoroutineScope(Dispatchers.IO).launch {
                        try {
                            api.sendMessage(baseUrl, token, clientId, text, tempId)
                        } finally {
                            pending.finish()
                        }
                    }
                }
            }
        }
    }
}
