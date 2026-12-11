package com.kruxsys.klex.emby

import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.jellyfin.JellyfinClient
import com.kruxsys.klex.jellyfin.JellyfinImages
import com.kruxsys.klex.jellyfin.JellyfinQuery
import com.kruxsys.klex.jellyfin.MbDialect
import com.kruxsys.klex.link.LinkHttp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Emby's headers, routes, addresses and versions ([MbDialect.EMBY]), as the rig's probe found them. */
class EmbyCoreTest {
    private val client = JellyfinClient(device = "SHIELD Android TV", deviceId = "abc-123", version = "2.7.0")

    @Test
    fun headersCarryTheTokenOnlyInXEmbyToken() {
        val h = MbDialect.EMBY.headers(client, "tok123").toMap()
        assertEquals("Emby Client=\"Klex\", Device=\"SHIELD%20Android%20TV\", DeviceId=\"abc-123\", Version=\"2.7.0\"", h["X-Emby-Authorization"])
        assertEquals("tok123", h["X-Emby-Token"])
        assertFalse(h.containsKey("Authorization"))
        assertFalse(h.getValue("X-Emby-Authorization").contains("tok123"))
        // Before sign-in: no token header at all.
        assertEquals(setOf("X-Emby-Authorization"), MbDialect.EMBY.headers(client, null).toMap().keys)
    }

    @Test
    fun jellyfinKeepsItsOneHeader() {
        val h = MbDialect.JELLYFIN.headers(client, "tok").toMap()
        assertEquals(setOf("Authorization"), h.keys)
        assertTrue(h.getValue("Authorization").startsWith("MediaBrowser ") && h.getValue("Authorization").endsWith("Token=\"tok\""))
    }

    @Test
    fun routesAreUserScopedUnderEmby() {
        val e = MbDialect.EMBY
        assertEquals("http://h:8096/emby/System/Info/Public", e.url("http://h:8096/", "/System/Info/Public"))
        assertEquals("/Users/u1/Views?UserId=u1", e.views("u1"))
        assertEquals("/Users/u1/Items/42?UserId=u1", e.item("u1", "42"))
        assertEquals("/Users/u1/Items/Resume?UserId=u1&Recursive=true", e.resume("u1"))
        assertEquals("/Users/u1/Items/Latest?UserId=u1", e.latest("u1"))
        assertEquals("/Users/u1/PlayedItems/42", e.played("u1", "42"))
        assertTrue(e.nextUp("u1").contains("LegacyNextUp=true"))
        assertEquals("/Videos/7/ms_7/Subtitles/2/Stream.vtt", e.subtitlePath("7", "ms_7", 2, "vtt"))
        assertEquals("/Videos/7/ms_7/Subtitles/2/0/Stream.vtt", MbDialect.JELLYFIN.subtitlePath("7", "ms_7", 2, "vtt"))
        assertEquals("emby:abc", e.serverKey("abc"))
        assertEquals(MbDialect.EMBY, MbDialect.forServerKey("emby:abc"))
        assertEquals(MbDialect.JELLYFIN, MbDialect.forServerKey("jf:abc"))
        assertNull(MbDialect.forServerKey("4f2a…plex"))
    }

    @Test
    fun libraryQueriesUseTheEmbyItemsRoute() {
        val q = JellyfinQuery.libraryPage("u1", "3", "movie", 120, 60, LibraryQuery(), MbDialect.EMBY)
        assertTrue(q, q.startsWith("/Users/u1/Items?UserId=u1&ParentId=3&Recursive=true&IncludeItemTypes=Movie&SortBy=SortName&SortOrder=Ascending"))
        assertTrue(q.contains("&StartIndex=120&Limit=60"))
        assertTrue(q.contains("ProviderIds"))
        val letter = JellyfinQuery.letterCount("u1", "3", "movie", "m", LibraryQuery(), MbDialect.EMBY)!!
        assertTrue(letter.startsWith("/Users/u1/Items?") && letter.contains("&NameLessThan=M&Limit=0"))
        assertTrue(JellyfinQuery.hubRequest("u1", JellyfinQuery.HUB_RESUME, 0, 20, MbDialect.EMBY)!!.startsWith("/Users/u1/Items/Resume?UserId=u1&Recursive=true&MediaTypes=Video"))
        assertTrue(JellyfinQuery.hubRequest("u1", JellyfinQuery.HUB_NEXT_UP, 0, 20, MbDialect.EMBY)!!.startsWith("/Shows/NextUp?UserId=u1&LegacyNextUp=true&StartIndex=0"))
        // Jellyfin's queries are unchanged by the dialect parameter.
        assertTrue(JellyfinQuery.libraryPage("u1", "3", "movie", 0, 60, LibraryQuery()).startsWith("/Items?userId=u1&ParentId=3"))
    }

    @Test
    fun imagesUseMaxSizeAndNoToken() {
        val url = JellyfinImages.url("http://h:8096", "jf:104:Primary:abc", 300, 450, MbDialect.EMBY)
        assertEquals("http://h:8096/emby/Items/104/Images/Primary?tag=abc&maxWidth=300&maxHeight=450&quality=90", url)
        assertEquals(
            "http://h:8096/Items/104/Images/Primary?tag=abc&fillWidth=300&fillHeight=450&quality=90",
            JellyfinImages.url("http://h:8096", "jf:104:Primary:abc", 300, 450)
        )
    }

    @Test
    fun addressesAreNormalisedWithoutTheApiPath() {
        assertEquals("http://emby.local:8096", EmbyUrl.normalise("emby.local"))
        assertEquals("http://emby.local:8096", EmbyUrl.normalise("emby.local:8096/emby"))
        assertEquals("https://media.example.com", EmbyUrl.normalise("https://media.example.com/emby/web/index.html"))
        assertEquals("https://media.example.com/sub", EmbyUrl.normalise("https://media.example.com/sub/web"))
        assertNull(EmbyUrl.normalise("ftp://x"))
        assertNull(EmbyUrl.normalise("https://user:pw@x"))
    }

    @Test
    fun versions() {
        assertTrue(EmbyVersion.isSupported("4.10.3.0"))
        assertTrue(EmbyVersion.isSupported("4.9.5.0"))
        assertTrue(EmbyVersion.isSupported("4.8.0.0"))
        assertFalse(EmbyVersion.isSupported("4.7.14.0"))
        assertNull(EmbyVersion.problem("4.10.3.0"))
        assertTrue(EmbyVersion.problem("4.7.1.0")!!.contains("too old"))
        assertTrue(EmbyVersion.problem("10.11.11")!!.contains("Jellyfin"))
        assertTrue(EmbyVersion.problem("4.10.3.0", "Jellyfin Server")!!.contains("Jellyfin"))
        assertTrue(EmbyVersion.problem(null)!!.contains("Emby"))
    }

    @Test
    fun tokensAreRedactedFromLoggedUrls() {
        val r = LinkHttp.redactUrl("http://h/emby/videos/1/master.m3u8?DeviceId=d&api_key=SECRET&X-Emby-Token=SECRET2&api-key=S3&access_token=S4")
        assertFalse(r, r.contains("SECRET") || r.contains("S3") || r.contains("S4"))
        assertTrue(r.contains("DeviceId=d"))
        assertEquals("http://h/x?ApiKey=***", LinkHttp.redactUrl("http://h/x?ApiKey=abc"))
        assertEquals("http://h/x?X-Plex-Token=***", LinkHttp.redactUrl("http://h/x?X-Plex-Token=abc"))
    }
}
