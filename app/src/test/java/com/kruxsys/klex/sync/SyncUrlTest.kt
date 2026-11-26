package com.kruxsys.klex.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SyncUrlTest {

    @Test
    fun addressesBecomeWebSocketUrls() {
        assertEquals("wss://sync.example.com", SyncUrl.normalise("sync.example.com"))
        assertEquals("wss://sync.example.com", SyncUrl.normalise(" wss://sync.example.com/ "))
        assertEquals("ws://203.0.113.5:8080", SyncUrl.normalise("http://203.0.113.5:8080"))
        assertEquals("wss://sync.example.com/ws", SyncUrl.normalise("HTTPS://sync.example.com/ws/"))
    }

    @Test
    fun emptyMeansNoServer() {
        assertEquals("", SyncUrl.normalise(""))
        assertEquals("", SyncUrl.normalise("   "))
        assertEquals("", SyncUrl.normalise(null))
    }

    @Test
    fun junkIsRejected() {
        assertNull(SyncUrl.normalise("ftp://sync.example.com"))
        assertNull(SyncUrl.normalise("wss://"))
        assertNull(SyncUrl.normalise("my server"))
    }
}
