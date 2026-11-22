package com.example.plexsync.ui.common

import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Short, plain words for a failed request, instead of an exception's class name and message. */
object ErrorText {

    fun describe(t: Throwable): String = when (val e = rootCause(t)) {
        is UnknownHostException -> "no network or the name didn't resolve"
        is SocketTimeoutException -> "timed out"
        is ConnectException, is NoRouteToHostException -> "connection refused or no route"
        is SSLException -> "secure connection failed"
        is IOException -> e.message?.takeIf { it.isNotBlank() && it.length <= 60 } ?: "network error"
        else -> e.message?.takeIf { it.isNotBlank() && it.length <= 60 } ?: e.javaClass.simpleName
    }

    private fun rootCause(t: Throwable): Throwable {
        var e = t
        // The network failure is usually wrapped (e.g. a paging or XML error around the socket's).
        while (e.cause != null && e.cause !== e && e !is UnknownHostException && e !is SocketTimeoutException) e = e.cause!!
        return e
    }
}
