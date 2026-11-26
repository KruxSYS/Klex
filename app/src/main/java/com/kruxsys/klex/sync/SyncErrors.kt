package com.kruxsys.klex.sync

/**
 * The sync server's error codes in plain words. Pure, so it is unit-tested.
 *
 * [fallback] is the server's own message, used for codes without wording here.
 */
object SyncErrors {
    fun message(code: String, fallback: String? = null): String = when (code) {
        "AUTH_REQUIRED" -> "Sign in to Plex to use watch parties."
        "AUTH_FAILED" -> "Plex didn't accept your sign-in for watch parties. Sign out and in again in Settings."
        "AUTH_UNAVAILABLE" -> "Can't check your Plex access right now. Try again in a minute."
        "NO_ACCESS" -> "You don't have access to that room's Plex server."
        "SERVER_MISMATCH" -> "This room belongs to another Plex server. Stop hosting and host again."
        "NO_ROOM" -> "That room doesn't exist any more."
        "ROOM_FULL" -> "That room is full."
        "ROOM_CLOSED", "ROOM_GONE" -> "The room was closed."
        "HOST_DISCONNECTED" -> "The host left. The room is closed."
        "TOO_MANY_ROOMS" -> "The sync server is full right now. Try again later."
        "TOO_MANY_CONNECTIONS" -> "Too many connections from your network. Try again later."
        "RATE_LIMITED" -> "Too much at once. Wait a moment."
        // Not a server code: the app couldn't connect at all.
        "UNREACHABLE" -> "Can't reach the sync server. Check Settings › Watch party › Sync server, then try again."
        else -> fallback?.takeIf { it.isNotBlank() } ?: code
    }
}
