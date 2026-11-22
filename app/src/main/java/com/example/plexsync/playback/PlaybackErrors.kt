package com.example.plexsync.playback

import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource

/** Plain words for a player error, instead of Media3's code names ("ERROR_CODE_IO_BAD_HTTP_STATUS"). */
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

    fun describe(errorCode: Int, httpStatus: Int? = null): String = when (errorCode) {
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS ->
            "The server refused the stream" + (httpStatus?.let { " (HTTP $it)" } ?: "")
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Lost the connection to the server"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "The file isn't on the server any more"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> "The stream couldn't be read"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
        PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED -> "This device can't decode this video or audio"
        PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
        PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED -> "The audio output failed"
        else -> "Playback failed (${PlaybackException.getErrorCodeName(errorCode)})"
    }

    /** The line shown in the player, with what the viewer can do next. */
    fun message(errorCode: Int, httpStatus: Int? = null): String =
        describe(errorCode, httpStatus) + ". Try another track, or Stop."
}
