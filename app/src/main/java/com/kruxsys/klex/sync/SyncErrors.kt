package com.kruxsys.klex.sync

import java.io.EOFException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import javax.net.ssl.SSLException

/**
 * The sync server's error codes in plain words. Pure, so it is unit-tested.
 *
 * [fallback] is the server's own message, used for codes without wording here.
 */
object SyncErrors {
    /** The sync server couldn't check a Jellyfin server (Klex's own wording; the server's is the same idea). */
    const val JELLYFIN_UNREACHABLE =
        "Watch together needs your Jellyfin server to be reachable from the Klex sync server, or a self-hosted sync server on your network."

    /** [jellyfin]: the app is signed in to Jellyfin, so sign-in and access problems name Jellyfin. */
    fun message(code: String, fallback: String? = null, jellyfin: Boolean = false): String =
        if (jellyfin) jellyfinMessage(code, fallback) else plexMessage(code, fallback)

    private fun jellyfinMessage(code: String, fallback: String?): String = when (code) {
        "AUTH_REQUIRED" -> "Sign in to Jellyfin to use watch parties."
        // The server says when Jellyfin sign-in is off on it; otherwise the token was refused.
        "AUTH_FAILED" -> fallback?.takeIf { it.contains("turned off", ignoreCase = true) }
            ?: "Jellyfin didn't accept your sign-in for watch parties. Sign out and in again in Settings."
        "AUTH_UNAVAILABLE" -> JELLYFIN_UNREACHABLE
        "NO_ACCESS" -> "You don't have access to that room's Jellyfin server."
        "SERVER_MISMATCH" -> "This room belongs to another Jellyfin server. Stop hosting and host again."
        else -> plexMessage(code, fallback)
    }

    private fun plexMessage(code: String, fallback: String?): String = when (code) {
        "AUTH_REQUIRED" -> "Sign in to Plex to use watch parties."
        "AUTH_FAILED" -> "Plex didn't accept your sign-in for watch parties. Sign out and in again in Settings."
        "AUTH_UNAVAILABLE" -> "Can't check your Plex access right now. Try again in a minute."
        "NO_ACCESS" -> "You don't have access to that room's Plex server."
        "SERVER_MISMATCH" -> "This room belongs to another Plex server. Stop hosting and host again."
        "NO_ROOM" -> "That room doesn't exist any more."
        "ROOM_FULL" -> "That room is full."
        "ROOM_CLOSED", "ROOM_GONE" -> "The room was closed."
        "HOST_DISCONNECTED" -> "The host left. The room is closed."
        // The server says which limit: its own room cap, rooms per account/address, or new rooms per minute.
        "TOO_MANY_ROOMS" -> fallback?.takeIf { it.isNotBlank() } ?: "The sync server is full right now. Try again later."
        "TOO_MANY_CONNECTIONS" -> "Too many connections from your network. Try again later."
        "RATE_LIMITED" -> "Too much at once. Wait a moment."
        // Not a server code: the app couldn't connect at all.
        "UNREACHABLE" -> "Can't reach the sync server. Check Settings › Watch party › Sync server, then try again."
        else -> fallback?.takeIf { it.isNotBlank() } ?: code
    }

    /**
     * Why a WebSocket connection to [url] failed, in words that make an on-device diagnosis possible:
     * the HTTP status of a refused handshake ([httpCode]), else the kind of network error.
     */
    fun describeFailure(error: Throwable?, httpCode: Int?, url: String): String {
        val host = hostOf(url)
        if (httpCode != null && httpCode > 0) {
            val what = when (httpCode) {
                403 -> " (refused)"
                404 -> " (not a sync server at this address)"
                426 -> " (upgrade required)"
                429 -> " (too many connections)"
                502, 503, 504 -> " (the server behind the proxy is down)"
                else -> ""
            }
            return "HTTP $httpCode$what from $host"
        }
        var e: Throwable? = error
        while (e != null) {
            when (e) {
                is UnknownHostException -> return "Can't find $host (DNS lookup failed)"
                is SSLException -> return "TLS error with $host: ${e.message ?: e.javaClass.simpleName}"
                is ConnectException, is NoRouteToHostException -> return "Connection to $host refused or unreachable"
                is SocketTimeoutException -> return "Timed out reaching $host"
                // ✅ Their own texts ("unexpected end of stream on http://…/...") used to reach the screen.
                is SocketException, is EOFException -> return "The connection to $host was cut off"
            }
            e = e.cause
        }
        return error?.message?.takeIf { it.isNotBlank() } ?: (error?.javaClass?.simpleName ?: "connection failed")
    }

    /** A close frame's code and reason (4001–4003 end a room, 4008 = no auth in time, 4009 = rate limited). */
    fun describeClose(code: Int, reason: String?): String =
        "closed $code" + (reason?.trim()?.takeIf { it.isNotEmpty() }?.let { " $it" } ?: "")

    /** Why a viewer's room ended, from the socket's [reason] ("closed 4001 HOST_DISCONNECTED"). */
    fun roomEnded(reason: String): String {
        val code = reason.substringAfterLast(' ')
        return if (code in SyncProtocol.CLIENT_ROOM_END_CODES) message(code) else "Lost the connection to the room."
    }

    /** The Sync screen's "can't connect" line: the address tried and why it failed. */
    fun unreachable(url: String, reason: String?): String {
        val why = reason?.trim()?.takeIf { it.isNotEmpty() }
        return "Can't reach the sync server ($url)" + (why?.let { ": $it" } ?: "") +
            ". Check Settings › Watch party › Sync server, then try again."
    }

    private fun hostOf(url: String): String {
        val afterScheme = url.substringAfter("://", url)
        return afterScheme.substringBefore('/').substringBefore('?').ifEmpty { url }.lowercase(Locale.ROOT)
    }
}
