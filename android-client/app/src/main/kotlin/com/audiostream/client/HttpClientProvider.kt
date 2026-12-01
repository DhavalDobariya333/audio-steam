package com.audiostream.client

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Shared OkHttpClient singleton so WebSockets, uploads, health checks,
 * command polling, and heartbeats reuse one ConnectionPool and Dispatcher
 * instead of spawning multiple background pools and TLS handshakes.
 */
object HttpClientProvider {
    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 3, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
    }
}
