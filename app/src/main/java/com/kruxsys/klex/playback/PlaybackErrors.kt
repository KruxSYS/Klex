package com.kruxsys.klex.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.kruxsys.klex.PlexApi
import java.io.IOException

/** What went wrong and what can be done, for the player's error view. [settingsHelp]: another track or quality may play. */
data class PlaybackProblem(val title: String, val detail: String, val settingsHelp: Boolean = false)

/** Plain words for a player error. Media3's code names ("ERROR_CODE_IO_BAD_HTTP_STATUS") only go to the log. */
object PlaybackErrors {

    /** The HTTP status behind [error], when the server answered with one. */
    fun httpStatus(error: Throwable): Int? {
        var e: Throwable? = error
        while (e != null) {
            if (e is HttpDataSource.InvalidResponseCodeException) return e.responseCode
            e = e.cause
        }
        return null
    }

    val CONNECTION_LOST = PlaybackProblem(
        "Lost the connection to the server",
        "Check your network and that the server is running, then try again."
    )

    /** The title itself couldn't be opened: its details didn't arrive, so there is nothing to stream yet. */
    fun notOpened(error: Throwable): PlaybackProblem = when ((error as? PlexApi.HttpStatusException)?.code) {
        null -> if (error is IOException) PlaybackProblem("Can't reach the server", CONNECTION_LOST.detail)
        else PlaybackProblem("This title couldn't be opened", "Try again in a moment.")
        401, 403 -> PlaybackProblem("The server refused this title", "Your access to it may have changed. Try again, or sign in again.")
        404, 410 -> PlaybackProblem("The server can't find this title", "It may have been moved or deleted.")
        in 502..504 -> PlaybackProblem("Can't reach the server", CONNECTION_LOST.detail)
        else -> PlaybackProblem("The server couldn't open this title", "Try again in a moment.")
    }

    /** The server said it can't make a stream; [reason] is its own explanation. */
    fun unplayable(reason: String) = PlaybackProblem("This can't be played right now", reason, settingsHelp = true)

    /** [local]: a downloaded copy with no server to stream it from. */
    fun problem(errorCode: Int, httpStatus: Int? = null, local: Boolean = false): PlaybackProblem {
        if (local) return PlaybackProblem(
            "The downloaded copy can't be played",
            "The file may be incomplete. Delete it in Downloads and download it again."
        )
        if (ErrorRecovery.cause(errorCode, httpStatus) == ErrorRecovery.Cause.NETWORK) return CONNECTION_LOST
        return when (errorCode) {
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> when (httpStatus) {
                401, 403 -> PlaybackProblem("The server refused the stream", "Your access to it may have changed. Try again, or sign in again.")
                404, 410 -> PlaybackProblem("The server can't find this file", "It may have been moved or deleted.")
                else -> PlaybackProblem(
                    "The server couldn't send the stream" + (httpStatus?.let { " (HTTP $it)" } ?: ""),
                    "Try again, or pick another quality.",
                    settingsHelp = true
                )
            }
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ->
                PlaybackProblem("The server can't find this file", "It may have been moved or deleted.")
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ->
                PlaybackProblem("The server's address isn't secure", "Check Settings › Server connection.")
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE ->
                PlaybackProblem("The stream couldn't be read", "The file may be damaged. Another quality may still play.", settingsHelp = true)
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED ->
                PlaybackProblem("This device can't play this video or audio", "Try another quality or audio track.", settingsHelp = true)
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED ->
                PlaybackProblem("The sound output failed", "Check the TV or receiver, or try another audio track.", settingsHelp = true)
            else -> PlaybackProblem("Playback stopped unexpectedly", "Try again, or pick another quality or track.", settingsHelp = true)
        }
    }
}
