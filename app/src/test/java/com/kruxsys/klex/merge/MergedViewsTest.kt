package com.kruxsys.klex.merge

import com.kruxsys.klex.LibraryQuery
import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexHub
import com.kruxsys.klex.PlexItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The merged library grid, Home rows and Details lines built from several sources. */
class MergedViewsTest {
    private fun m(key: String, server: String, title: String, year: Int = 2020, added: Long = 0, rating: Double? = null,
                  offset: Long = 0, count: Int = 0, viewed: Long? = null, sort: String? = null) =
        PlexItem(ratingKey = key, title = title, titleSort = sort, type = "movie", year = year, addedAt = added, rating = rating,
            viewOffsetMs = offset, viewCount = count, lastViewedAt = viewed, serverId = server, durationMs = 100_000)

    private val library = listOf(
        m("1", "plex", "The Matrix", 1999, added = 10, rating = 8.7, sort = "Matrix"),
        m("2", "plex", "Alien", 1979, added = 30, rating = 8.5),
        m("3", "jf:s", "Zodiac", 2007, added = 20, offset = 5_000, viewed = 50),
        m("4", "jf:s", "brazil", 1985, added = 40, count = 1),
        m("5", "emby:e", "#9", 2009, added = 5)
    )

    @Test
    fun sortsAndFilters() {
        assertEquals(listOf("#9", "Alien", "brazil", "The Matrix", "Zodiac"), MergedLibrary.apply(library, LibraryQuery()).map { it.title })
        assertEquals(listOf("brazil", "Alien", "Zodiac", "The Matrix", "#9"), MergedLibrary.apply(library, LibraryQuery(sort = LibraryQuery.SORT_ADDED)).map { it.title })
        assertEquals(listOf("#9", "Zodiac", "The Matrix", "brazil", "Alien"), MergedLibrary.apply(library, LibraryQuery(sort = LibraryQuery.SORT_YEAR)).map { it.title })
        assertEquals("The Matrix", MergedLibrary.apply(library, LibraryQuery(sort = LibraryQuery.SORT_RATING)).first().title)
        assertEquals(listOf("#9", "Alien", "The Matrix", "Zodiac"), MergedLibrary.apply(library, LibraryQuery(unwatched = true)).map { it.title })
        assertEquals(listOf("Zodiac"), MergedLibrary.apply(library, LibraryQuery(inProgress = true)).map { it.title })
    }

    @Test
    fun letterStartsFollowTheSortTitle() {
        val sorted = MergedLibrary.apply(library, LibraryQuery())
        assertEquals(0, MergedLibrary.letterStart(sorted, "#"))
        assertEquals(1, MergedLibrary.letterStart(sorted, "A"))
        assertEquals(2, MergedLibrary.letterStart(sorted, "b"))
        assertEquals(3, MergedLibrary.letterStart(sorted, "M")) // "The Matrix" sorts as "Matrix"
        assertEquals(4, MergedLibrary.letterStart(sorted, "Q")) // no Q: the next title
        assertEquals(4, MergedLibrary.letterStart(sorted, "Z"))
        assertEquals(0, MergedLibrary.letterStart(emptyList(), "M"))
    }

    @Test
    fun libraryRows() {
        assertEquals(listOf("Zodiac"), MergedLibrary.continueWatching(library, 10).map { it.title })
        assertEquals(listOf("brazil", "Alien"), MergedLibrary.recentlyAdded(library, 2).map { it.title })
        val show = PlexItem(ratingKey = "s", title = "S", type = "show", leafCount = 6, viewedLeafCount = 2)
        assertTrue(MergedLibrary.isInProgress(show))
        assertTrue(!MergedLibrary.isInProgress(show.copy(viewedLeafCount = 6)))
    }

    @Test
    fun homeThatDidNotLoadIsAnErrorNotEmpty() {
        val lost = java.io.IOException("connection lost")
        val some = Result.success(listOf(PlexItem(ratingKey = "1", title = "A", type = "movie")))
        val none = Result.success(emptyList<PlexItem>())
        val noHubs = Result.success(emptyList<PlexHub>())
        assertEquals(lost, HomeRows.failure(none, Result.failure(lost)))
        assertEquals(lost, HomeRows.failure(Result.failure(lost), Result.failure(lost)))
        assertNull(HomeRows.failure(some, Result.failure(lost)))
        assertNull(HomeRows.failure(Result.failure(lost), noHubs))
        assertNull(HomeRows.failure(none, noHubs))
    }

    @Test
    fun mergedHomeRows() {
        val plexCw = listOf(
            m("1", "plex", "Alpha", offset = 10_000, viewed = 100),
            PlexItem(ratingKey = "e9", title = "Ep 2", type = "episode", grandparentTitle = "Show", parentIndex = 1, index = 2, serverId = "plex")
        )
        val jfCw = listOf(m("a", "jf:s", "Alpha", offset = 20_000, viewed = 300), m("b", "jf:s", "Bravo", offset = 1_000, viewed = 200))
        val jfHubs = listOf(
            PlexHub("jf.nextup", "jf:nextup", "Next Up", "episode", false,
                listOf(PlexItem(ratingKey = "n2", title = "Ep 2", type = "episode", grandparentTitle = "Show", parentIndex = 1, index = 2, serverId = "jf:s"))),
            PlexHub("jf.recentlyadded.3", null, "Recently Added in Movies", "movie", false, listOf(m("c", "jf:s", "Charlie", added = 50), m("a", "jf:s", "Alpha", added = 10)))
        )
        val plexHubs = listOf(
            PlexHub("home.movies.recent", "/hubs/x", "Recently Added Movies", "movie", false, listOf(m("1", "plex", "Alpha", added = 60))),
            PlexHub("home.playlists", null, "Playlists", "movie", false, listOf(m("p", "plex", "Mix")))
        )
        val rows = HomeRows.merged(
            listOf(HomeRows.SourceHome("Plex", plexCw, plexHubs), HomeRows.SourceHome("Jellyfin · Den", jfCw, jfHubs)),
            pick = { it.first() }
        )
        assertEquals(listOf(HomeRows.CONTINUE_ID, "merged.nextup", "merged.recent.movies", "src0.home.playlists"), rows.map { it.id })
        val cw = rows[0].items
        assertEquals(listOf("Alpha", "Bravo"), cw.map { it.title })
        assertEquals("a", cw[0].ratingKey) // the copy watched last, with its progress
        assertEquals(20_000L, cw[0].viewOffsetMs)
        assertEquals(listOf("e9"), rows[1].items.map { it.ratingKey }) // Plex's on-deck and Jellyfin's Next Up: one card
        assertEquals(1, rows[1].items[0].copies.size)
        assertEquals(listOf("Alpha", "Charlie"), rows[2].items.map { it.title }) // newest first, Alpha once
        assertEquals("Playlists · Plex", rows[3].title)
    }

    @Test
    fun nextUpIsOnePerShowAndSkipsShowsInContinueWatching() {
        fun ep(key: String, server: String, show: String, s: Int, e: Int, offset: Long = 0, viewed: Long? = null) =
            PlexItem(ratingKey = key, title = "Episode $e", type = "episode", grandparentTitle = show, parentIndex = s, index = e,
                serverId = server, viewOffsetMs = offset, lastViewedAt = viewed, durationMs = 60_000)
        // Screenshot 05: Jellyfin has S1E3 in progress; Emby lists S1E2 (Continue Watching at 0 s and Next Up);
        // Jellyfin's Next Up has S2E2. Next Up showed S1E2 and S2E2 beside the S1E3 in progress.
        val jf = HomeRows.SourceHome(
            "Jellyfin", listOf(ep("j13", "jf:s", "Test Show", 1, 3, offset = 20_000, viewed = 300)),
            listOf(PlexHub("jf.nextup", "jf:nextup", "Next Up", "episode", false, listOf(ep("j22", "jf:s", "Test Show", 2, 2))))
        )
        val emby = HomeRows.SourceHome(
            "Emby", listOf(ep("e12", "emby:e", "Test Show", 1, 2)),
            listOf(PlexHub("jf.nextup", "jf:nextup", "Next Up", "episode", false, listOf(ep("e12", "emby:e", "Test Show", 1, 2))))
        )
        val rows = HomeRows.merged(listOf(jf, emby), pick = { it.first() })
        assertEquals(listOf("j13"), rows.first { it.id == HomeRows.CONTINUE_ID }.items.map { it.ratingKey })
        assertTrue("Test Show is in Continue Watching: no Next Up for it", rows.none { it.id == "merged.nextup" })

        // Not in progress anywhere: one entry, from the source that watched the show last, the other source's
        // same episode as its copy.
        val jf2 = HomeRows.SourceHome("Jellyfin", emptyList(), listOf(PlexHub("jf.nextup", null, "Next Up", "episode", false,
            listOf(ep("j22", "jf:s", "Test Show", 2, 2, viewed = 500), ep("jx", "jf:s", "Other Show", 1, 1)))))
        val emby2 = HomeRows.SourceHome("Emby", emptyList(), listOf(PlexHub("jf.nextup", null, "Next Up", "episode", false,
            listOf(ep("e12", "emby:e", "Test Show", 1, 2, viewed = 100), ep("e22", "emby:e", "Test Show", 2, 2)))))
        val next = HomeRows.merged(listOf(emby2, jf2), pick = { it.first() }).first { it.id == "merged.nextup" }.items
        assertEquals(listOf("j22", "jx"), next.map { it.ratingKey })
        assertEquals(listOf("e22"), next[0].copies.map { it.ratingKey })
        // Tied (nobody knows when): pick decides, still one per show.
        val tie = HomeRows.nextUp(listOf(ep("a", "jf:s", "S", 1, 1), ep("b", "emby:e", "S", 1, 1)), emptyList(), emptyList()) { l -> l.last() }
        assertEquals(listOf("b"), tie.map { it.ratingKey })
        assertEquals(listOf("a"), tie[0].copies.map { it.ratingKey })
    }

    @Test
    fun homeRowsBySource() {
        val rows = HomeRows.bySource(listOf(
            HomeRows.SourceHome("Plex", listOf(m("1", "plex", "Alpha", offset = 5)), emptyList()),
            HomeRows.SourceHome("Emby · Attic", listOf(m("x", "emby:e", "Alpha", offset = 5)), listOf(PlexHub("jf.continue", null, "Continue Watching", "movie", false, listOf(m("x", "emby:e", "Alpha")))))
        ))
        assertEquals(listOf("Continue Watching · Plex", "Continue Watching · Emby · Attic"), rows.map { it.title })
        assertEquals(listOf(HomeRows.CONTINUE_ID, "src1.continue"), rows.map { it.id })
    }

    @Test
    fun episodesShowTheNewestCopy() {
        fun ep(key: String, e: Int, watched: Boolean = false, offset: Long = 0, viewed: Long? = null) =
            PlexEpisode(key, "Ep $e", 1, e, null, watched, 1_000_000, offset, null, viewed)
        val page = listOf(ep("p1", 1, watched = true, viewed = 100), ep("p2", 2), ep("p3", 3, offset = 5_000, viewed = 400))
        val jf = listOf(ep("j1", 1, watched = false, viewed = 300), ep("j2", 2, offset = 9_000, viewed = 200), ep("j3", 3, watched = true, viewed = 100))
        val out = MediaMerge.newestEpisodeStates(page, listOf(jf))
        assertEquals(listOf("p1", "p2", "p3"), out.map { it.ratingKey }) // still the page's episodes
        assertEquals(listOf(false, false, false), out.map { it.isWatched }) // E1 unwatched later on Jellyfin
        assertEquals(listOf(0L, 9_000L, 5_000L), out.map { it.viewOffsetMs })
    }

    @Test
    fun copyLines() {
        assertEquals("4K Dolby Vision · TrueHD Atmos 7.1", CopyLines.version(false, null, "4K Dolby Vision", "TrueHD Atmos 7.1"))
        assertEquals("3 Seasons", CopyLines.version(true, 3, "4K", null))
        assertEquals("1 Season", CopyLines.version(true, 1, null, null))
        assertNull(CopyLines.version(false, null, null, " "))
    }
}
