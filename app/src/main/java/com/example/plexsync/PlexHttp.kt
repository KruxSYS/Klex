package com.example.plexsync

import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** Shared HTTP for Plex API calls. */
object PlexHttp {
    /** ✅ One client for every PlexApi instance: each OkHttpClient owns its own pools and threads. */
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /** Short timeouts for /identity probes; shares [client]'s connection pool. */
    val probeClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
    }
}

/** Token plus X-Plex identity headers for a Plex API request. */
fun Request.Builder.plexHeaders(token: String, clientId: String): Request.Builder = this
    .header("X-Plex-Token", token)
    .header("Accept", "application/xml")
    .header("X-Plex-Client-Identifier", clientId)
    .header("X-Plex-Product", "PlexSync")
    .header("X-Plex-Version", "1.0")
    .header("X-Plex-Platform", "Android")
    .header("X-Plex-Device", "AndroidTV")
