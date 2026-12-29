package com.kruxsys.klex.playback

import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource

/**
 * What the player does about an error. Pure, so every case is tested.
 *
 * ✅ A lost connection is never the device's fault: it used to be treated like an unplayable file, so Klex said
 * "Can't direct play this here", asked the unreachable server to convert, and ended on a black screen 47 s later.
 */
object ErrorRecovery {

    enum class Cause {
        /** The server can't be reached, or a proxy in front of it says so. */
        NETWORK,

        /** The server answered, but won't send this. */
        SERVER,

        /** The bytes arrived and can't be played. */
        MEDIA
    }

    enum class Action {
        /** Say so, with Try again. */
        SHOW,

        /** A broken downloaded copy: play it from the server. */
        STREAM_COPY,

        /** Plex's DASH stream failed: the usual HLS stream, once ([TrueHdDelivery.retryWithHls]). */
        RETRY_HLS,

        /** The original file doesn't play: let the server convert it. */
        CONVERT
    }

    fun cause(errorCode: Int, httpStatus: Int? = null): Cause = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> Cause.NETWORK
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> if (httpStatus in SERVER_AWAY) Cause.NETWORK else Cause.SERVER
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
        PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
        PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED -> Cause.SERVER
        else -> Cause.MEDIA
    }

    fun action(cause: Cause, isLocal: Boolean, serverThere: Boolean, isDirectPlay: Boolean, dashCanRetry: Boolean): Action = when {
        isLocal -> if (serverThere) Action.STREAM_COPY else Action.SHOW
        cause == Cause.NETWORK -> Action.SHOW
        isDirectPlay -> Action.CONVERT
        dashCanRetry -> Action.RETRY_HLS
        else -> Action.SHOW
    }

    /** What the viewer is told when Klex carries on by itself. */
    fun notice(action: Action, cause: Cause): String? = when (action) {
        Action.SHOW -> null
        Action.STREAM_COPY -> "The downloaded copy didn't play. Streaming it instead"
        Action.RETRY_HLS -> "That stream didn't start. Trying another way"
        Action.CONVERT ->
            if (cause == Cause.SERVER) "The server didn't send the original file. Converting it instead"
            else "The original doesn't play here. Converting it instead"
    }

    /** A failed request that is worth repeating for as long as the viewer can wait ([StallWatch]). */
    @OptIn(UnstableApi::class)
    fun isConnectionLoss(error: Throwable): Boolean {
        var e: Throwable? = error
        while (e != null) {
            // A bad status is an HttpDataSourceException too, so it is asked first.
            if (e is HttpDataSource.InvalidResponseCodeException) return e.responseCode in SERVER_AWAY
            if (e is HttpDataSource.HttpDataSourceException) return cause(e.reason) == Cause.NETWORK
            e = e.cause
        }
        return false
    }

    /** Wait before asking again after the [attempt]th failure in a row (from 1). */
    fun retryDelayMs(attempt: Int): Long = ((attempt - 1).coerceAtLeast(0) * 1000L).coerceAtMost(3000L)

    /** Bad gateway, unavailable, gateway timeout: the server behind the address is gone or starting. */
    private val SERVER_AWAY = 502..504
}
