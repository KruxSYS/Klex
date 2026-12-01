package com.kruxsys.klex.downloads

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.kruxsys.klex.AppPrefs
import com.kruxsys.klex.PlexApi
import com.kruxsys.klex.PlexClientId
import com.kruxsys.klex.PlexServer

/**
 * Where each Plex server can be reached right now, and with which token, for the download data source.
 * The activity hands over the servers whenever they load (with the address that won the race); when the
 * download service runs without it, the list is fetched from plex.tv with the saved sign-in (at most every 5 min).
 */
object DownloadServers {
    private const val TAG = "PlexDownloads"
    private const val REFETCH_MS = 5 * 60_000L

    @Volatile
    private var servers: List<PlexServer> = emptyList()

    @Volatile
    private var lastFetchAt = 0L

    private val fetchLock = Any()

    fun update(list: List<PlexServer>) {
        if (list.isNotEmpty()) servers = list
    }

    /** A server already known, by its id as it appears in a download URI. */
    fun known(serverKey: String): PlexServer? = servers.firstOrNull { DownloadUrls.serverKey(it.clientIdentifier) == serverKey }

    /**
     * The server for [serverKey], fetching the account's servers when it isn't known. Blocking (call on a
     * loader thread). Throws [DownloadAuthException] without a sign-in or when the server can't be found.
     */
    fun require(context: Context, serverKey: String): PlexServer {
        known(serverKey)?.let { return it }
        synchronized(fetchLock) {
            known(serverKey)?.let { return it }
            val now = SystemClock.elapsedRealtime()
            if (lastFetchAt == 0L || now - lastFetchAt > REFETCH_MS) {
                lastFetchAt = now
                val prefs = AppPrefs(context)
                val token = prefs.activeToken
                if (token.isBlank()) throw DownloadAuthException("Sign in to Plex to download")
                try {
                    update(PlexApi(token, PlexClientId.get(context)).fetchServers(prefs.connectionPolicy()))
                } catch (t: Throwable) {
                    Log.w(TAG, "Couldn't list Plex servers for a download: ${t.javaClass.simpleName}")
                }
            }
            return known(serverKey) ?: throw DownloadAuthException(DownloadErrors.SIGN_IN)
        }
    }
}
