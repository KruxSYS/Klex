package com.kruxsys.klex.ui.common

import org.json.JSONException
import org.xml.sax.SAXException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException

/** Short, plain words for a failed request, instead of an exception's class name and message. */
object ErrorText {

    fun describe(t: Throwable): String = when (val e = rootCause(t)) {
        is UnknownHostException -> "no network or the name didn't resolve"
        is InterruptedIOException -> "timed out"
        is ConnectException, is NoRouteToHostException -> "connection refused or no route"
        is SSLException -> if (certificateRefused(e)) "its security certificate isn't trusted" else "secure connection failed"
        // ✅ Their own texts reached the screen: "Connection reset", or "\n not found: limit=0 content=…".
        is SocketException, is EOFException -> "the connection was cut off"
        is JSONException, is SAXException -> "unexpected answer"
        is IOException -> e.message?.takeIf { it.isNotBlank() && it.length <= 60 } ?: "network error"
        else -> e.message?.takeIf { it.isNotBlank() && it.length <= 60 } ?: e.javaClass.simpleName
    }

    private fun rootCause(t: Throwable): Throwable {
        var e = t
        // The network failure is usually wrapped (e.g. a paging or XML error around the socket's).
        // ✅ Stop at the kind of failure we have words for: under a refused certificate sits Java's own
        // CertPathValidatorException, whose text used to reach the screen.
        while (e.cause != null && e.cause !== e && e !is UnknownHostException && e !is InterruptedIOException && e !is SSLException) e = e.cause!!
        return e
    }

    private fun certificateRefused(e: Throwable): Boolean = generateSequence(e.cause) { it.cause }.take(8).any { it is CertificateException }
}
