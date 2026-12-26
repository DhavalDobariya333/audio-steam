package com.audiostream.chat

import android.app.Application

class ChatApp : Application() {
    override fun onCreate() {
        super.onCreate()
        ChatNotificationHelper.ensureChannels(this)
    }
}
