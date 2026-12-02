package com.kruxsys.klex.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Watch parties on Jellyfin (2.5.0): the auth frame, the host media payload, room scoping and wording. */
class SyncJellyfinTest {

    private val itemId = "0000000000000000000000000000c0de"

    @Test
    fun jellyfinAuthCarriesKindUrlAndToken() {
        val a = SyncProtocol.authJellyfin("http://jellyfin.example.com:8096", "tok")
        assertEquals("auth", a.getString("t"))
        assertEquals("jellyfin", a.getString("kind"))
        assertEquals("http://jellyfin.example.com:8096", a.getString("url"))
        assertEquals("tok", a.getString("token"))
        // Plex's stays exactly as before: no kind.
        assertFalse(SyncProtocol.auth("tok").has("kind"))
    }

    @Test
    fun jellyfinHostMediaUsesTheItemIdWithoutThePlexKey() {
        val m = SyncProtocol.hostMedia(itemId, "movie", "A film", null, jellyfin = true) as JSONObject
        assertEquals(itemId, m.getString("ratingKey"))
        assertEquals(itemId, m.getString("id"))
        assertEquals("jellyfin", m.getString("backend"))
        assertFalse(m.has("plex"))
        val plex = SyncProtocol.hostMedia("12345", "movie", "A film", null) as JSONObject
        assertTrue(plex.has("plex"))
        assertFalse(plex.has("backend"))
    }

    @Test
    fun aClientReadsAJellyfinItemIdFromTheHostsState() {
        val media = SyncProtocol.hostMedia(itemId, "episode", "Episode 1", null, jellyfin = true)
        val state = JSONObject().put("media", media).put("playing", true).put("posMs", 1000)
        assertEquals(itemId, SyncProtocol.extractRatingKey(state))
        // A bare non-numeric id alone is still not taken (web viewers' rule), so ratingKey must be there.
        val bare = JSONObject().put("media", JSONObject().put("id", itemId))
        assertNull(SyncProtocol.extractRatingKey(bare))
    }

    @Test
    fun jellyfinRoomsAreScopedByTheirJfServerId() {
        val msg = JSONObject(
            """{"t":"hosts","serverTime":1,"hosts":[
              {"key":"AAAA","name":"Ada","serverId":"jf:00000000000000000000000000000a01","media":{"ratingKey":"$itemId"}},
              {"key":"BBBB","name":"Plex","serverId":"0000000000000000000000000000000000000a01"}
            ],"servers":[]}"""
        )
        val rows = SyncProtocol.hostsForServer(SyncProtocol.parseHosts(msg), "jf:00000000000000000000000000000a01")
        assertEquals(listOf("AAAA"), rows.map { it.key })
    }

    @Test
    fun errorsNameJellyfin() {
        assertEquals(SyncErrors.JELLYFIN_UNREACHABLE, SyncErrors.message("AUTH_UNAVAILABLE", "anything", jellyfin = true))
        assertTrue(SyncErrors.message("AUTH_FAILED", "Jellyfin did not accept this sign-in.", jellyfin = true).startsWith("Jellyfin didn't accept"))
        assertEquals(
            "Jellyfin sign-in is turned off on this sync server.",
            SyncErrors.message("AUTH_FAILED", "Jellyfin sign-in is turned off on this sync server.", jellyfin = true)
        )
        assertEquals("You don't have access to that room's Jellyfin server.", SyncErrors.message("NO_ACCESS", null, jellyfin = true))
        // Codes with no Jellyfin wording fall back to the shared ones; Plex wording is unchanged.
        assertEquals("That room is full.", SyncErrors.message("ROOM_FULL", null, jellyfin = true))
        assertEquals("Can't check your Plex access right now. Try again in a minute.", SyncErrors.message("AUTH_UNAVAILABLE"))
    }
}
