package com.kruxsys.klex.sync

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/** Watch parties are for Plex (January 2027): nothing about a Jellyfin or Emby server goes to the sync server. */
class SyncPlexOnlyTest {

    @Test
    fun theSignInIsThePlexTokenAlone() {
        val a = SyncProtocol.auth("ptok")
        assertEquals(setOf("t", "token"), a.keys().asSequence().toSet())
        assertEquals("ptok", a.getString("token"))
    }

    @Test
    fun hostedMediaIsPlexs() {
        val m = SyncProtocol.hostMedia("12345", "movie", "A film", null) as JSONObject
        assertEquals("12345", m.getJSONObject("plex").getString("ratingKey"))
        assertFalse(m.has("backend"))
    }

    @Test
    fun theSyncCodeKnowsNoOtherKindOfServer() {
        val dir = File("src/main/java/com/kruxsys/klex/sync")
        val files = dir.listFiles { f -> f.extension == "kt" }!!
        assert(files.size > 5)
        for (f in files) assertFalse(f.name, Regex("jellyfin|emby|mediabrowser", RegexOption.IGNORE_CASE).containsMatchIn(f.readText()))
    }
}
