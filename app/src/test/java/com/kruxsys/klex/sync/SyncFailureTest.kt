package com.kruxsys.klex.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

class SyncFailureTest {

    private val url = "wss://krex.example.com"

    @Test
    fun dnsFailureNamesTheHost() {
        val t = UnknownHostException("Unable to resolve host \"krex.example.com\": No address associated with hostname")
        assertEquals("Can't find krex.example.com (DNS lookup failed)", SyncErrors.describeFailure(t, null, url))
    }

    @Test
    fun handshakeStatusWins() {
        val t = java.net.ProtocolException("Expected HTTP 101 response but was '403 Forbidden'")
        assertEquals("HTTP 403 (refused) from krex.example.com", SyncErrors.describeFailure(t, 403, url))
        assertEquals("HTTP 502 (the server behind the proxy is down) from krex.example.com", SyncErrors.describeFailure(t, 502, url))
        assertEquals("HTTP 400 from krex.example.com", SyncErrors.describeFailure(t, 400, url))
    }

    @Test
    fun networkErrorsByKindIncludingWrapped() {
        assertTrue(SyncErrors.describeFailure(SSLHandshakeException("bad cert"), null, url).startsWith("TLS error with krex.example.com: bad cert"))
        assertEquals("Connection to krex.example.com refused or unreachable", SyncErrors.describeFailure(ConnectException("refused"), null, url))
        assertEquals("Timed out reaching krex.example.com", SyncErrors.describeFailure(IOException("x", SocketTimeoutException()), null, url))
        assertEquals("boom", SyncErrors.describeFailure(IOException("boom"), null, url))
        assertEquals("Connection to 10.0.0.2:9010 refused or unreachable", SyncErrors.describeFailure(ConnectException(), null, "ws://10.0.0.2:9010/ws"))
    }

    @Test
    fun closesAndTheScreenLine() {
        assertEquals("closed 4008 AUTH_TIMEOUT", SyncErrors.describeClose(4008, "AUTH_TIMEOUT"))
        assertEquals("closed 1006", SyncErrors.describeClose(1006, " "))
        assertEquals(
            "Can't reach the sync server (wss://krex.example.com): Can't find krex.example.com (DNS lookup failed). " +
                "Check Settings › Watch party › Sync server, then try again.",
            SyncErrors.unreachable(url, "Can't find krex.example.com (DNS lookup failed)")
        )
        assertTrue(SyncErrors.unreachable(url, null).startsWith("Can't reach the sync server (wss://krex.example.com). "))
    }
}
