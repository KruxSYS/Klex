package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import com.kruxsys.klex.jellyfin.MbDialect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SourceTest {
    private val jf = Source.mediaBrowser(MbDialect.JELLYFIN, "http://jf:8096", "u1", "viewer", "abc", "Den")
    private val emby = Source.mediaBrowser(MbDialect.EMBY, "http://emby:8096", "u2", "viewer", "def", "Attic")

    @Test
    fun idsAreTheRoomScopes() {
        assertEquals("jf:abc", jf.id)
        assertEquals("emby:def", emby.id)
        assertEquals(Backend.EMBY, emby.kind)
        assertEquals(MbDialect.EMBY, emby.dialect)
        assertEquals("Emby · Attic", emby.label)
        assertEquals("Plex", Source.plex().label)
        assertEquals(listOf("PLEX", "JF", "EMBY"), listOf(Source.plex(), jf, emby).map { it.tag })
    }

    @Test
    fun jsonRoundTripAndBrokenEntries() {
        val list = listOf(Source.plex(), jf, emby)
        assertEquals(list, Source.listFromJson(Source.listToJson(list)))
        // A broken entry is dropped, never the whole list; a duplicate id is kept once.
        val text = """[{"id":"plex","kind":"plex"},{"id":"x","kind":"martian"},{"id":"jf:1","kind":"jellyfin"},
            {"id":"emby:def","kind":"emby","url":"http://e","userId":"u"},{"id":"plex","kind":"plex"}]"""
        assertEquals(listOf("plex", "emby:def"), Source.listFromJson(text).map { it.id })
        assertEquals(emptyList<Source>(), Source.listFromJson("not json"))
        assertEquals(emptyList<Source>(), Source.listFromJson(null))
    }

    @Test
    fun addingAgainReplacesAndOrderMoves() {
        val list = Source.withSource(listOf(Source.plex(), jf), emby)
        assertEquals(listOf("plex", "jf:abc", "emby:def"), list.map { it.id })
        val again = Source.withSource(list, jf.copy(userName = "other"))
        assertEquals(listOf("plex", "jf:abc", "emby:def"), again.map { it.id })
        assertEquals("other", again[1].userName)
        assertEquals(listOf("emby:def", "plex", "jf:abc"), Source.moved(list, "emby:def", -5).map { it.id })
        assertEquals(listOf("jf:abc", "plex", "emby:def"), Source.moved(list, "plex", 1).map { it.id })
        assertTrue(Source.moved(list, "nope", 1) === list)
    }
}
