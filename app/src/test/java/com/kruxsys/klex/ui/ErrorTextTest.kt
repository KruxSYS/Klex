package com.kruxsys.klex.ui

import com.kruxsys.klex.ui.common.ErrorText
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Test
import org.xml.sax.SAXException
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertPathValidatorException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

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

    @Test
    fun certificateProblemsAreInPlainWords() {
        val refused = SSLHandshakeException("java.security.cert.CertPathValidatorException: Trust anchor for certification path not found.")
        refused.initCause(CertificateException("Trust anchor for certification path not found.", CertPathValidatorException("Trust anchor for certification path not found.")))
        assertEquals("its security certificate isn't trusted", ErrorText.describe(refused))
        assertEquals("its security certificate isn't trusted", ErrorText.describe(RuntimeException("load failed", refused)))
        assertEquals("secure connection failed", ErrorText.describe(SSLHandshakeException("connection closed")))
    }

    @Test
    fun parserErrorsAreInPlainWords() {
        assertEquals("unexpected answer", ErrorText.describe(JSONException("Value <html> of type String cannot be converted")))
        assertEquals("unexpected answer", ErrorText.describe(SAXException("Unexpected token")))
    }

    @Test
    fun aCutConnectionIsInPlainWords() {
        assertEquals("the connection was cut off", ErrorText.describe(SocketException("Connection reset")))
        assertEquals("the connection was cut off", ErrorText.describe(IOException("unexpected end of stream", EOFException("\\n not found: limit=0 content=…"))))
        // OkHttp's limit on a whole request, which closes the socket under it.
        assertEquals("timed out", ErrorText.describe(InterruptedIOException("timeout").apply { initCause(SocketException("Socket closed")) }))
        assertEquals("connection refused or no route", ErrorText.describe(ConnectException("refused")))
    }
}
