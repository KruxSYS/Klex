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

    private val url = "wss://klex.example.com"

    @Test
    fun dnsFailureNamesTheHost() {
        val t = UnknownHostException("Unable to resolve host \"klex.example.com\": No address associated with hostname")
        assertEquals("Can't find klex.example.com (DNS lookup failed)", SyncErrors.describeFailure(t, null, url))
    }

    @Test
    fun handshakeStatusWins() {
        val t = java.net.ProtocolException("Expected HTTP 101 response but was '403 Forbidden'")
        assertEquals("HTTP 403 (refused) from klex.example.com", SyncErrors.describeFailure(t, 403, url))
        assertEquals("HTTP 502 (the server behind the proxy is down) from klex.example.com", SyncErrors.describeFailure(t, 502, url))
        assertEquals("HTTP 400 from klex.example.com", SyncErrors.describeFailure(t, 400, url))
    }

    @Test
    fun networkErrorsByKindIncludingWrapped() {
        assertTrue(SyncErrors.describeFailure(SSLHandshakeException("bad cert"), null, url).startsWith("TLS error with klex.example.com: bad cert"))
        assertEquals("Connection to klex.example.com refused or unreachable", SyncErrors.describeFailure(ConnectException("refused"), null, url))
        assertEquals("Timed out reaching klex.example.com", SyncErrors.describeFailure(IOException("x", SocketTimeoutException()), null, url))
        val cut = "The connection to klex.example.com was cut off"
        assertEquals(cut, SyncErrors.describeFailure(IOException("unexpected end of stream on http://klex.example.com/...", java.io.EOFException()), null, url))
        assertEquals(cut, SyncErrors.describeFailure(java.net.SocketException("Connection reset"), null, url))
        assertEquals("boom", SyncErrors.describeFailure(IOException("boom"), null, url))
        assertEquals("Connection to 10.0.0.2:9010 refused or unreachable", SyncErrors.describeFailure(ConnectException(), null, "ws://10.0.0.2:9010/ws"))
    }

    @Test
    fun aRoomThatEndedSaysWhy() {
        assertEquals("The host left. The room is closed.", SyncErrors.roomEnded("closed 4001 HOST_DISCONNECTED"))
        assertEquals("The room was closed.", SyncErrors.roomEnded("closed 4002 ROOM_CLOSED"))
        assertEquals("Lost the connection to the room.", SyncErrors.roomEnded("closed 1006"))
        assertEquals("Lost the connection to the room.", SyncErrors.roomEnded("Timed out reaching klex.example.com"))
    }

    @Test
    fun closesAndTheScreenLine() {
        assertEquals("closed 4008 AUTH_TIMEOUT", SyncErrors.describeClose(4008, "AUTH_TIMEOUT"))
        assertEquals("closed 1006", SyncErrors.describeClose(1006, " "))
        assertEquals(
            "Can't reach the sync server (wss://klex.example.com): Can't find klex.example.com (DNS lookup failed). " +
                "Check Settings › Watch party › Sync server, then try again.",
            SyncErrors.unreachable(url, "Can't find klex.example.com (DNS lookup failed)")
        )
        assertTrue(SyncErrors.unreachable(url, null).startsWith("Can't reach the sync server (wss://klex.example.com). "))
    }
}
