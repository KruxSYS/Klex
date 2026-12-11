package com.kruxsys.klex.sources

import com.kruxsys.klex.Backend
import com.kruxsys.klex.LibraryApi
import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexApi.PlexPage
import com.kruxsys.klex.PlexDetails
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexExtra
import com.kruxsys.klex.PlexGenre
import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.PlexPlaybackMeta
import com.kruxsys.klex.PlexSeason
import com.kruxsys.klex.PlexServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** Calls go to the server their base URL names; what comes back carries that server's id. */
class SourceRouterTest {

    /** Answers with one item titled after itself, and records the calls it got. */
    private class Fake(val name: String) : LibraryApi {
        val calls = mutableListOf<String>()
        private fun item(key: String) = PlexItem(ratingKey = key, title = name, type = "movie")
        override fun fetchSectionItemsPaged(serverBaseUrl: String, serverToken: String, sectionKey: String, start: Int, size: Int, query: LibraryQuery) =
            PlexPage(1, listOf(item("p"))).also { calls += "page $serverBaseUrl $serverToken" }
        override fun fetchGenres(serverBaseUrl: String, serverToken: String, sectionKey: String) = emptyList<PlexGenre>()
        override fun fetchHomeHubs(serverBaseUrl: String, serverToken: String, count: Int) = listOf(PlexHub("h", null, "Hub", "movie", false, listOf(item("h"))))
        override fun fetchSectionHubs(serverBaseUrl: String, serverToken: String, sectionKey: String, count: Int) = emptyList<PlexHub>()
        override fun fetchContinueWatching(serverBaseUrl: String, serverToken: String, size: Int) = listOf(item("c"))
        override fun fetchHubItems(serverBaseUrl: String, serverToken: String, hubKey: String, start: Int, size: Int) = PlexPage(0, emptyList<PlexItem>())
        override fun search(serverBaseUrl: String, serverToken: String, query: String, limit: Int) = listOf(item("s"))
        override fun fetchSeasons(serverBaseUrl: String, serverToken: String, showRatingKey: String) = emptyList<PlexSeason>()
        override fun fetchEpisodes(serverBaseUrl: String, serverToken: String, seasonRatingKey: String) = emptyList<PlexEpisode>()
        override fun fetchShowEpisodes(serverBaseUrl: String, serverToken: String, showRatingKey: String) = emptyList<PlexItem>()
        override fun findStartForLetter(serverBaseUrl: String, serverToken: String, sectionKey: String, letter: String, pageSize: Int, query: LibraryQuery) = 0
        override fun fetchPlaybackMeta(serverBaseUrl: String, serverToken: String, ratingKey: String): PlexPlaybackMeta = throw UnsupportedOperationException()
        override fun setWatched(serverBaseUrl: String, serverToken: String, ratingKey: String, watched: Boolean) {
            calls += "watched $ratingKey $watched"
        }
        override fun fetchDetails(serverBaseUrl: String, serverToken: String, ratingKey: String) =
            PlexDetails(ratingKey = ratingKey, type = "movie", title = name, related = listOf(PlexHub("r", null, "More", "movie", false, listOf(item("r")))))
        override fun fetchExtras(serverBaseUrl: String, serverToken: String, ratingKey: String) = emptyList<PlexExtra>()
        override fun fetchRelated(serverBaseUrl: String, serverToken: String, ratingKey: String) = emptyList<PlexHub>()
        override fun fetchActorItems(serverBaseUrl: String, serverToken: String, sectionId: String, actorId: String, size: Int) = emptyList<PlexItem>()
    }

    private fun server(id: String, url: String, kind: Backend) = PlexServer(id, id, url, listOf(url), "tok-$id", kind = kind)

    @Test
    fun routesByBaseUrlAndStampsTheServer() {
        val plex = Fake("plex")
        val jf = Fake("jellyfin")
        val emby = Fake("emby")
        val r = SourceRouter()
        r.plex = plex
        r.register(server("plexsrv", "https://1-2-3-4.abc.plex.direct:32400", Backend.PLEX), plex)
        r.register(server("jf:a", "http://jf.local:8096", Backend.JELLYFIN), jf)
        r.register(server("emby:b", "http://emby.local:8096/", Backend.EMBY), emby)

        assertEquals("jellyfin", r.search("http://jf.local:8096", "t", "x", 10).single().title)
        assertEquals("jf:a", r.search("http://jf.local:8096", "t", "x", 10).single().serverId)
        // Trailing slash and case don't matter.
        assertEquals("emby:b", r.fetchContinueWatching("HTTP://EMBY.local:8096", "t", 5).single().serverId)
        assertEquals("emby:b", r.fetchHomeHubs("http://emby.local:8096", "t", 5).single().items.single().serverId)
        assertEquals("emby:b", r.fetchDetails("http://emby.local:8096", "t", "1").related.single().items.single().serverId)
        assertEquals("plexsrv", r.fetchSectionItemsPaged("https://1-2-3-4.abc.plex.direct:32400", "t", "1", 0, 10, LibraryQuery()).items.single().serverId)
        r.setWatched("http://jf.local:8096", "t", "42", true)
        assertEquals(listOf("watched 42 true"), jf.calls)
    }

    @Test
    fun anUnknownAddressIsThePlexServerAtAnotherConnection() {
        val plex = Fake("plex")
        val r = SourceRouter()
        r.plex = plex
        r.register(server("plexsrv", "https://a.plex.direct:32400", Backend.PLEX), plex)
        val item = r.search("https://192-0-2-10.b.plex.direct:32400", "t", "x", 10).single()
        assertEquals("plex", item.title)
        assertEquals("plexsrv", item.serverId)
    }

    @Test
    fun reRegisteringMovesTheServerAndApiLookupIsById() {
        val plex = Fake("plex")
        val r = SourceRouter()
        r.plex = plex
        val s = server("plexsrv", "https://a.plex.direct:32400", Backend.PLEX)
        r.register(s, plex)
        r.register(s.copy(baseUrl = "https://b.plex.direct:32400"), plex)
        assertSame(plex, r.apiFor(s))
        val jfApi = Fake("jf")
        val jf = server("jf:a", "http://jf.local:8096", Backend.JELLYFIN)
        assertNull(r.apiFor(jf))
        r.register(jf, jfApi)
        assertSame(jfApi, r.apiFor(jf))
        assertNull(r.mediaBrowserApi(jf)) // a fake, not a JellyfinApi
        r.unregister("jf:a")
        assertNull(r.apiFor(jf))
    }
}
