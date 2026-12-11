package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 2.6.x → 2.7.0: the one signed-in backend becomes the first source; nothing else is added. */
class SourceMigrationTest {
    private fun snap(
        hasSources: Boolean = false,
        backend: String? = null,
        plex: Boolean = false,
        jfUrl: String? = null,
        jfUser: String? = null,
        jfServer: String? = null,
        jfToken: Boolean = false
    ) = SourceMigration.Snapshot(hasSources, backend, plex, jfUrl, jfUser, "viewer", jfServer, "Den", jfToken)

    @Test
    fun plexInstallKeepsItsSignIn() {
        val r = SourceMigration.migrate(snap(plex = true))!!
        assertEquals(listOf(Source.plex()), r.sources)
        assertNull(r.moveJellyfinTokenTo)
        // "plex" written by 2.5/2.6 reads the same as no key.
        assertEquals(listOf(Source.plex()), SourceMigration.migrate(snap(backend = "plex", plex = true))!!.sources)
    }

    @Test
    fun jellyfinInstallBecomesAJellyfinSource() {
        val r = SourceMigration.migrate(snap(backend = "jellyfin", jfUrl = "http://jf.local:8096", jfUser = "u1", jfServer = "abc", jfToken = true))!!
        val src = r.sources.single()
        assertEquals("jf:abc", src.id)
        assertEquals(Backend.JELLYFIN, src.kind)
        assertEquals("http://jf.local:8096", src.url)
        assertEquals("u1", src.userId)
        assertEquals("Den", src.serverName)
        assertEquals("jf:abc", r.moveJellyfinTokenTo)
    }

    @Test
    fun bothTokensKeepOnlyTheActiveOne() {
        // A Jellyfin user who also had Plex signed in: no surprise merge; Plex is one "Add source" away.
        val r = SourceMigration.migrate(snap(backend = "jellyfin", plex = true, jfUrl = "http://h", jfUser = "u", jfServer = "s", jfToken = true))!!
        assertEquals(listOf("jf:s"), r.sources.map { it.id })
        val p = SourceMigration.migrate(snap(backend = "plex", plex = true, jfUrl = "http://h", jfUser = "u", jfServer = "s", jfToken = true))!!
        assertEquals(listOf("plex"), p.sources.map { it.id })
    }

    @Test
    fun nothingSignedInIsAnEmptyList() {
        assertEquals(emptyList<Source>(), SourceMigration.migrate(snap())!!.sources)
        // Jellyfin chosen but its token gone (or no server id from before 2.5.0): nothing to keep.
        assertEquals(emptyList<Source>(), SourceMigration.migrate(snap(backend = "jellyfin", jfUrl = "http://h", jfUser = "u", jfServer = "s"))!!.sources)
        assertEquals(emptyList<Source>(), SourceMigration.migrate(snap(backend = "jellyfin", jfUrl = "http://h", jfUser = "u", jfServer = "", jfToken = true))!!.sources)
    }

    @Test
    fun runsOnlyOnce() {
        assertNull(SourceMigration.migrate(snap(hasSources = true, plex = true)))
    }
}
