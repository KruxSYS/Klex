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

    @Test
    fun blankAndRetiredAddressesAreStale() {
        org.junit.Assert.assertTrue(SyncUrl.isStale(null))
        org.junit.Assert.assertTrue(SyncUrl.isStale(""))
        org.junit.Assert.assertTrue(SyncUrl.isStale("   "))
        org.junit.Assert.assertTrue(SyncUrl.isStale("wss://plexsync.209.wf"))
        org.junit.Assert.assertTrue(SyncUrl.isStale("WSS://PlexSync.209.wf:443/ws"))
        org.junit.Assert.assertTrue(SyncUrl.isStale("plexsync.209.wf"))
        org.junit.Assert.assertTrue(SyncUrl.isStale("wss://krex.kruxsys.com"))
        org.junit.Assert.assertTrue(SyncUrl.isStale("wss://KREX.kruxsys.com/ws"))
        org.junit.Assert.assertFalse(SyncUrl.isStale("wss://klex.kruxsys.com"))
        org.junit.Assert.assertFalse(SyncUrl.isStale("ws://192.168.1.10:9010"))
        org.junit.Assert.assertFalse(SyncUrl.isStale("wss://sync.example.com"))
        org.junit.Assert.assertFalse(SyncUrl.isStale("wss://plexsync.209.wf.example.com"))
    }
}
