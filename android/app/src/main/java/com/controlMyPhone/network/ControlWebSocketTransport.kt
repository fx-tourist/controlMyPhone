package com.controlMyPhone.network

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

internal fun createControlWebSocketClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(0, TimeUnit.MILLISECONDS)
    // Application heartbeats account for in-flight data and verify a pong queued after the data.
    // A fixed protocol ping deadline can expire while its frame is still behind a large message.
    .pingInterval(0, TimeUnit.SECONDS)
    .build()
