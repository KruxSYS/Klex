package com.kruxsys.klex.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Krex: auth, server-tagged hellos and server-scoped room lists (fixtures use fake ids). */
class SyncScopingTest {

    private val serverX = "0000000000000000000000000000000000000a01"
    private val serverY = "0000000000000000000000000000000000000b02"

    @Test
    fun auth_carriesTheToken() {
        val m = SyncProtocol.auth("token-abc")
        assertEquals("auth", m.getString("t"))
        assertEquals("token-abc", m.getString("token"))
    }

    @Test
    fun helloHost_namesItsServer_orLeavesItOut() {
        val tagged = SyncProtocol.helloHost("TV", serverX)
        assertEquals("hello", tagged.getString("t"))
        assertEquals("host", tagged.getString("role"))
        assertEquals("TV", tagged.getString("name"))
        assertEquals(serverX, tagged.getString("serverId"))
        assertFalse(SyncProtocol.helloHost("TV", null).has("serverId"))
        assertFalse(SyncProtocol.helloHost("TV", "").has("serverId"))
    }

    @Test
    fun parseHosts_readsServerId_fromTheRowOrItsSource() {
        val msg = JSONObject("""{"t":"hosts","hosts":[
            {"key":"AAAA-BBBB","hostName":"Living room","serverId":"$serverX","source":{"serverId":"$serverX","serverName":"Home"}},
            {"key":"CCCC-DDDD","hostName":"Old","source":{"serverId":"$serverY"}},
            {"key":"EEEE-FFFF","hostName":"Older","source":null}
        ],"servers":[{"serverId":"$serverX","serverName":"Home","rooms":1,"channels":0}]}""")
        val rows = SyncProtocol.parseHosts(msg)
        assertEquals(serverX, rows[0].serverId)
        assertEquals(serverY, rows[1].serverId)
        assertNull(rows[2].serverId)
    }

    @Test
    fun hostsForServer_keepsOnlyTheCurrentServersRoomsAndChannels() {
        val rows = listOf(
            HostRow("A", "a", 0, null, null, null, false, serverId = serverX),
            HostRow("B", "b", 0, null, null, null, false, isChannel = true, serverId = serverX),
            HostRow("C", "c", 0, null, null, null, false, serverId = serverY)
        )
        assertEquals(listOf("A", "B"), SyncProtocol.hostsForServer(rows, serverX).map { it.key })
        assertEquals(listOf("C"), SyncProtocol.hostsForServer(rows, serverY).map { it.key })
        // No current server yet: nothing to show.
        assertTrue(SyncProtocol.hostsForServer(rows, null).isEmpty())
    }

    @Test
    fun hostsForServer_anOlderUnscopedServerListsEverything() {
        val rows = listOf(
            HostRow("A", "a", 0, null, null, null, false),
            HostRow("B", "b", 0, null, null, null, false)
        )
        assertEquals(2, SyncProtocol.hostsForServer(rows, serverX).size)
    }

    @Test
    fun parseAuth_readsTheVerifiedServers() {
        val ok = SyncProtocol.parseAuth(JSONObject("""{"t":"auth","ok":true,"servers":[
            {"serverId":"$serverX","serverName":"Home","owned":true,"canManage":true},
            {"serverId":"$serverY","serverName":"Friend","owned":false,"canManage":false},
            {"serverName":"no id"}
        ],"limits":{"channelsPerServer":5}}"""))
        assertTrue(ok.ok)
        assertEquals(2, ok.servers.size)
        assertEquals(AuthServer(serverX, "Home", owned = true, canManage = true), ok.servers[0])
        assertFalse(ok.servers[1].owned)

        val refused = SyncProtocol.parseAuth(JSONObject("""{"t":"auth","ok":false,"servers":[]}"""))
        assertFalse(refused.ok)
        assertTrue(refused.servers.isEmpty())
    }

    @Test
    fun errorCodes_endOrRefuseTheSessionAsTheyShould() {
        assertTrue("NO_ACCESS" in SyncProtocol.CLIENT_ROOM_END_CODES)
        assertTrue("AUTH_FAILED" in SyncProtocol.SESSION_REFUSED_CODES)
        assertTrue("SERVER_MISMATCH" in SyncProtocol.SESSION_REFUSED_CODES)
        assertTrue("AUTH_UNAVAILABLE" in SyncProtocol.AUTH_CODES)
        assertFalse("AUTH_UNAVAILABLE" in SyncProtocol.SESSION_REFUSED_CODES)
    }

    @Test
    fun syncErrors_arePlainWords() {
        assertEquals("You don't have access to that room's Plex server.", SyncErrors.message("NO_ACCESS"))
        assertTrue(SyncErrors.message("AUTH_REQUIRED").startsWith("Sign in to Plex"))
        assertTrue(SyncErrors.message("AUTH_FAILED").contains("Plex"))
        assertTrue(SyncErrors.message("AUTH_UNAVAILABLE").contains("right now"))
        assertTrue(SyncErrors.message("UNREACHABLE").startsWith("Can't reach the sync server"))
        // Unknown codes fall back to the server's message, then the code.
        assertEquals("Something odd", SyncErrors.message("WEIRD", "Something odd"))
        assertEquals("WEIRD", SyncErrors.message("WEIRD", ""))
    }
}
