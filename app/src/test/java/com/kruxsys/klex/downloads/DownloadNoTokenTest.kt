package com.kruxsys.klex.downloads

import com.kruxsys.klex.PlexPlaybackParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Plex token must never be stored with a download: not in its request URI (kept by Media3's index), not in
 * the request data, the record JSON or the saved metadata XML.
 */
class DownloadNoTokenTest {
    private val token = "fakeToken0000000000"
    private val server = "0000000000000000000000000000000000000000"

    private fun fixture(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("downloads/$name")!!.use { it.readBytes().toString(Charsets.UTF_8) }

    @Test
    fun requestUriAndDataCarryNoToken() {
        val uri = DownloadUrls.requestUri(server, "/library/parts/2001/1600000000/file.mkv")
        assertFalse(DownloadSecrets.containsSecret(uri, token))
        // DownloadRequest.data is left empty by KlexDownloads; the id is the cache key.
        assertFalse(DownloadSecrets.containsSecret(DownloadUrls.idFor(server, "1001"), token))
    }

    @Test
    fun recordJsonCarriesNoToken() {
        for (name in listOf("record_movie.json", "record_episode.json")) {
            val json = DownloadRecord.fromJsonText(fixture(name))!!.toJson().toString()
            assertFalse(DownloadSecrets.containsSecret(json, token))
        }
    }

    @Test
    fun metadataIsScrubbed() {
        // A reply that (unusually) echoes the token in a URL and as an attribute.
        val withToken = fixture("meta_episode.xml").replace(
            "thumb=\"/library/metadata/1102/thumb/1600000000\"",
            "thumb=\"/library/metadata/1102/thumb/1600000000?X-Plex-Token=$token\" note=\"$token\""
        )
        assertTrue(DownloadSecrets.containsSecret(withToken, token))
        val clean = DownloadSecrets.scrub(withToken, token)
        assertFalse(DownloadSecrets.containsSecret(clean, token))
        // Still a usable reply.
        val meta = PlexPlaybackParser.parseXml(clean, "1102")
        assertEquals("/library/metadata/1102/thumb/1600000000", meta.thumb)
    }

    @Test
    fun scrubRemovesEncodedAndMidQueryParameters() {
        val s = DownloadSecrets.scrub("/a?x=1&amp;X-Plex-Token=abc&y=2 /b?X-Plex-Token=def", null)
        assertEquals("/a?x=1&y=2 /b", s)
    }
}
