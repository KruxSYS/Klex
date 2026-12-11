package com.kruxsys.klex.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.7.0: the auth frame for several sources, and rooms listed across their servers. */
class SyncMultiSourceTest {
    private val plex = SyncProtocol.Cred("plex", "ptok")
    private val jf = SyncProtocol.Cred("jellyfin", "jtok", "http://jf:8096")
    private val emby = SyncProtocol.Cred("emby", "etok", "http://emby:8096", "u1", "dev1")

    @Test
    fun oneSourceSendsTheOldFrameByteForByte() {
        assertEquals(SyncProtocol.auth("ptok").toString(), SyncProtocol.authFor(listOf(plex)).toString())
        assertEquals(SyncProtocol.authJellyfin("http://jf:8096", "jtok").toString(), SyncProtocol.authFor(listOf(jf)).toString())
        assertNull(SyncProtocol.authFor(emptyList()))
    }

    @Test
    fun embyNamesItsUserAndDevice() {
        val f = SyncProtocol.authFor(listOf(emby))!!
        assertEquals("auth", f.getString("t"))
        assertEquals("emby", f.getString("kind"))
        assertEquals("http://emby:8096", f.getString("url"))
        assertEquals("u1", f.getString("userId"))
        assertEquals("dev1", f.getString("deviceId"))
    }

    @Test
    fun severalSourcesGoInOneFramePlexFirst() {
        val f = SyncProtocol.authFor(listOf(emby, jf, plex))!!
        assertEquals("auth", f.getString("t"))
        assertFalse(f.has("token"))
        val creds = f.getJSONArray("creds")
        assertEquals(listOf("plex", "emby", "jellyfin"), (0 until creds.length()).map { creds.getJSONObject(it).getString("kind") })
        assertEquals("etok", creds.getJSONObject(1).getString("token"))
        assertFalse(creds.getJSONObject(0).has("url"))
        val many = SyncProtocol.authFor(List(9) { SyncProtocol.Cred("jellyfin", "t$it", "http://h$it") })!!
        assertEquals(SyncProtocol.MAX_CREDS, many.getJSONArray("creds").length())
    }

    @Test
    fun roomsFromEveryServerAndNoMediaBrowserChannels() {
        fun row(key: String, server: String?, channel: Boolean = false) =
            HostRow(key = key, hostName = key, clientCount = 0, serverName = null, mediaTitle = null, mediaType = null, playing = false, isChannel = channel, serverId = server)
        val rows = listOf(row("A", "plexsrv"), row("C1", "plexsrv", true), row("B", "jf:x"), row("C2", "jf:x", true), row("D", "emby:y"), row("E", "other"))
        assertEquals(listOf("D", "A", "C1", "B"), SyncProtocol.hostsForServers(rows, listOf("emby:y", "plexsrv", "jf:x")).map { it.key })
        assertEquals(emptyList<HostRow>(), SyncProtocol.hostsForServers(rows, emptyList()))
        // An old sync server without serverIds: everything, as before.
        val old = listOf(row("A", null), row("B", null))
        assertEquals(old, SyncProtocol.hostsForServers(old, listOf("plexsrv")))
        assertTrue(SyncProtocol.isMediaBrowserScope("emby:y"))
        assertFalse(SyncProtocol.isMediaBrowserScope("abcdef"))
    }
}

class SyncEmbyMediaTest {
    @Test
    fun embyMediaCarriesItsBackendAndNoPlexBlock() {
        val m = SyncProtocol.hostMedia("104", "movie", "Test Pattern One", null, emby = true) as org.json.JSONObject
        org.junit.Assert.assertEquals("emby", m.getString("backend"))
        org.junit.Assert.assertEquals("104", m.getString("ratingKey"))
        org.junit.Assert.assertFalse(m.has("plex"))
        val p = SyncProtocol.hostMedia("5", "movie", "x", null) as org.json.JSONObject
        org.junit.Assert.assertTrue(p.has("plex"))
        org.junit.Assert.assertFalse(p.has("backend"))
    }
}
