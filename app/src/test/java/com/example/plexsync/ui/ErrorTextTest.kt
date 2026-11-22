package com.example.plexsync.ui

import com.example.plexsync.ui.common.ErrorText
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ErrorTextTest {

    @Test
    fun dnsFailureIsPlain() {
        val e = UnknownHostException("Unable to resolve host \"server.example.invalid\": No address associated with hostname")
        assertEquals("no network or the name didn't resolve", ErrorText.describe(e))
    }

    @Test
    fun wrappedCauseIsFound() {
        assertEquals("timed out", ErrorText.describe(RuntimeException("load failed", SocketTimeoutException("read"))))
        assertEquals("connection refused or no route", ErrorText.describe(IOException("x", ConnectException("refused"))))
    }

    @Test
    fun shortMessagesKeptLongOnesReplaced() {
        assertEquals("HTTP 502", ErrorText.describe(IOException("HTTP 502")))
        assertEquals("network error", ErrorText.describe(IOException("x".repeat(80))))
        assertEquals("IllegalStateException", ErrorText.describe(IllegalStateException()))
    }
}
