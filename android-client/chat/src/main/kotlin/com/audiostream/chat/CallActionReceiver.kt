package com.audiostream.chat

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class CallActionReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_ACCEPT = "com.audiostream.chat.ACTION_CALL_ACCEPT"
        const val ACTION_DECLINE = "com.audiostream.chat.ACTION_CALL_DECLINE"
        const val ACTION_END = "com.audiostream.chat.ACTION_CALL_END"
        const val INCOMING_NOTIF_ID = 4302
    }

    override fun onReceive(context: Context, intent: Intent) {
        val mgr = context.getSystemService(NotificationManager::class.java)
        mgr?.cancel(INCOMING_NOTIF_ID)

        when (intent.action) {
            ACTION_ACCEPT -> {
                WebRtcCallManager.acceptIncomingCall(context)
                context.startActivity(Intent(context, CallActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                })
            }
            ACTION_DECLINE -> WebRtcCallManager.declineIncomingCall(context, "")
            ACTION_END -> WebRtcCallManager.endCall("notification_end")
        }
    }
}
