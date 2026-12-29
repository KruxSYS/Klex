package com.kruxsys.klex.downloads

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** No usable sign-in or server for a download right now; it fails and can be retried later. */
class DownloadAuthException(message: String) : IOException(message)

/** A failed download's reason, in words. Pure. */
object DownloadErrors {
    const val SIGN_IN = "Sign in again or server unavailable"
    const val CUT_SHORT = "Part of the file is missing. Retry to get the rest"

    @OptIn(UnstableApi::class)
    fun reason(t: Throwable?): String {
        if (t == null) return "Download failed"
        var c: Throwable? = t
        var depth = 0
        while (c != null && depth < 8) {
            when (c) {
                is DownloadAuthException -> return c.message ?: SIGN_IN
                is ShortDownloadException -> return CUT_SHORT
                is HttpDataSource.InvalidResponseCodeException -> return httpReason(c.responseCode)
                is UnknownHostException, is ConnectException -> return "Server unavailable"
                is SocketTimeoutException -> return "Network timed out"
            }
            val msg = c.message.orEmpty()
            if ("ENOSPC" in msg || "No space left" in msg) return "Not enough space on this device"
            c = c.cause
            depth++
        }
        return when (t) {
            is IOException -> "Network or storage error"
            else -> "Download failed (${t.javaClass.simpleName})"
        }
    }

    fun httpReason(code: Int): String = when (code) {
        401, 403 -> SIGN_IN
        404, 410 -> "The file is no longer on the server"
        in 500..599 -> "Server error (HTTP $code)"
        else -> "HTTP $code from the server"
    }
}
