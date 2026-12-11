package com.kruxsys.klex.merge

import com.kruxsys.klex.PlexGuids
import com.kruxsys.klex.PlexItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Merge/dedupe rules for titles on several servers (2.7.0). */
class MergeTest {
    private fun movie(key: String, server: String, title: String, year: Int?, vararg ids: Pair<String, String>, viewed: Long? = null, offset: Long = 0, count: Int = 0) =
        PlexItem(ratingKey = key, title = title, type = "movie", year = year, serverId = server, guids = mapOf(*ids), lastViewedAt = viewed, viewOffsetMs = offset, viewCount = count)

    private fun show(key: String, server: String, title: String, year: Int?, vararg ids: Pair<String, String>) =
        PlexItem(ratingKey = key, title = title, type = "show", year = year, serverId = server, guids = mapOf(*ids))

    private fun episode(key: String, server: String, show: String, s: Int, e: Int, vararg ids: Pair<String, String>, viewed: Long? = null, offset: Long = 0) =
        PlexItem(ratingKey = key, title = "Ep $e", type = "episode", grandparentTitle = show, parentIndex = s, index = e, serverId = server,
            guids = mapOf(*ids), lastViewedAt = viewed, viewOffsetMs = offset)

    // ------------------------------------------------------------------ keys

    @Test
    fun titlesNormalise() {
        assertEquals("amelie", MergeKeys.normaliseTitle("Amélie!"))
        assertEquals("fast and furious 6", MergeKeys.normaliseTitle("Fast & Furious  6"))
        assertEquals("star wars episode iv a new hope", MergeKeys.normaliseTitle("Star Wars: Episode IV – A New Hope"))
        assertEquals("", MergeKeys.normaliseTitle(null))
    }

    @Test
    fun plexGuidsBecomeProviderIds() {
        assertEquals(mapOf("imdb" to "tt0133093", "tmdb" to "603", "tvdb" to "169"),
            PlexGuids.parse(listOf("imdb://tt0133093", "tmdb://603", "tvdb://169", "plex://movie/5d776825")))
        assertEquals(mapOf("imdb" to "tt0133093"), PlexGuids.parse(listOf("com.plexapp.agents.imdb://tt0133093?lang=en")))
        assertEquals(mapOf("tmdb" to "603"), PlexGuids.parse(listOf("com.plexapp.agents.themoviedb://603?lang=en")))
        // A legacy episode path isn't the episode's own id; local and zero ids mean nothing.
        assertEquals(emptyMap<String, String>(), PlexGuids.parse(listOf("com.plexapp.agents.thetvdb://81189/1/2?lang=en", "local://123", "tmdb://0")))
    }

    @Test
    fun idsMatchAcrossServersButNotAcrossKinds() {
        val a = movie("1", "plexA", "The Matrix", 1999, "imdb" to "tt0133093")
        val b = movie("x9", "jf:s", "Matrix", 1998, "imdb" to "tt0133093")
        assertTrue(MergeKeys.same(a, b)) // ids win over a different title and year
        val showSameNumber = show("2", "emby:e", "The Matrix", 1999, "tmdb" to "603")
        assertFalse(MergeKeys.same(movie("3", "plexA", "X", 2000, "tmdb" to "603"), showSameNumber))
    }

    @Test
    fun titleAndYearFallbackUnlessIdsDisagree() {
        val a = movie("1", "plexA", "Whiskey Signal 1", 2020)
        val b = movie("104", "emby:e", "whiskey signal 1", 2020)
        assertTrue(MergeKeys.same(a, b))
        assertFalse(MergeKeys.same(a, b.copy(year = 2021)))
        assertFalse(MergeKeys.same(a.copy(year = null), b.copy(year = null))) // not enough to go on
        // Two remakes with the same name and year but different TMDB ids stay apart.
        assertFalse(MergeKeys.same(a.copy(guids = mapOf("tmdb" to "1")), b.copy(guids = mapOf("tmdb" to "2"))))
        // One side without ids still matches by title + year.
        assertTrue(MergeKeys.same(a.copy(guids = mapOf("tmdb" to "1")), b))
        assertNull(MergeKeys.titleKey(PlexItem(ratingKey = "s", title = "Season 1", type = "season", year = 2020)))
    }

    @Test
    fun episodesMatchByShowSeasonAndNumber() {
        val a = episode("e1", "plexA", "Test Show", 1, 2)
        val b = episode("77", "jf:s", "Test Show", 1, 2)
        assertTrue(MergeKeys.same(a, b))
        assertFalse(MergeKeys.same(a, episode("78", "jf:s", "Test Show", 1, 3)))
        assertFalse(MergeKeys.same(a, episode("79", "jf:s", "Other Show", 1, 2)))
        assertTrue(MergeKeys.same(a.copy(guids = mapOf("tvdb" to "555")), episode("80", "emby:e", "Renamed", 9, 9, "tvdb" to "555")))
    }

    // ------------------------------------------------------------------ merge

    @Test
    fun copiesCollapseInFirstSeenOrder() {
        val items = listOf(
            movie("1", "plexA", "Alpha", 2020),
            movie("2", "plexA", "Bravo", 2020),
            movie("a", "jf:s", "Bravo", 2020),
            movie("b", "jf:s", "Charlie", 2020),
            movie("104", "emby:e", "alpha", 2020)
        )
        val merged = MediaMerge.merge(items)
        assertEquals(listOf("Alpha", "Bravo", "Charlie"), merged.map { it.title })
        assertEquals(listOf("104"), merged[0].copies.map { it.ratingKey })
        assertEquals(listOf("a"), merged[1].copies.map { it.ratingKey })
        assertTrue(merged[2].copies.isEmpty())
    }

    @Test
    fun theSameItemTwiceCountsOnce() {
        val ep = PlexItem(ratingKey = "e2", title = "Ep 2", type = "episode", grandparentTitle = "Test Show", parentIndex = 1, index = 2, serverId = "emby:e")
        assertEquals(1, MediaMerge.merge(listOf(ep, ep.copy())).size)
        assertTrue(MediaMerge.merge(listOf(ep, ep.copy())).single().copies.isEmpty())
    }

    @Test
    fun aServersOwnDuplicatesStaySeparate() {
        val merged = MediaMerge.merge(listOf(movie("1", "plexA", "Alpha", 2020), movie("2", "plexA", "Alpha", 2020), movie("x", "jf:s", "Alpha", 2020)))
        assertEquals(2, merged.size)
        assertEquals(listOf("x"), merged[0].copies.map { it.ratingKey })
        assertTrue(merged[1].copies.isEmpty())
    }

    @Test
    fun unmatchedItemsAndOtherKindsStayApart() {
        val merged = MediaMerge.merge(listOf(movie("1", "plexA", "Alpha", 2020), show("s", "jf:s", "Alpha", 2020), movie("9", "emby:e", "Alpha", 2019)))
        assertEquals(3, merged.size)
    }

    @Test
    fun theNewestCopyGivesTheState() {
        val plex = movie("1", "plexA", "Alpha", 2020, viewed = 100, offset = 10_000)
        val jf = movie("a", "jf:s", "Alpha", 2020, viewed = 500, count = 1)
        val card = MediaMerge.merge(listOf(plex, jf)).single()
        assertEquals("1", card.ratingKey) // the picked copy plays
        assertEquals(0L, card.viewOffsetMs) // …showing that it was finished on Jellyfin later
        assertEquals(1, card.viewCount)
        assertTrue(card.isWatched)
        assertEquals(500L, card.lastViewedAt)
        // Continue Watching picks the copy holding the progress.
        val cw = MediaMerge.merge(listOf(plex.copy(lastViewedAt = 900), jf)) { MediaMerge.newest(it) ?: it.first() }.single()
        assertEquals("1", cw.ratingKey)
        assertEquals(10_000L, cw.viewOffsetMs)
        assertEquals(listOf("a"), MediaMerge.allCopies(cw).drop(1).map { it.ratingKey })
    }

    // ------------------------------------------------------------------ preferred source

    @Test
    fun preferredSourceFirstThenBestQuality() {
        val plex = movie("1", "4f2a-plex", "Alpha", 2020)
        val jf = movie("a", "jf:s", "Alpha", 2020)
        val emby = movie("104", "emby:e", "Alpha", 2020)
        val copies = listOf(plex, jf, emby)
        val q = mapOf(
            "1" to CopyQuality("1080", null, 6),
            "a" to CopyQuality("4k", "HDR10", 6),
            "104" to CopyQuality("4k", "Dolby Vision", 2)
        )
        val order = listOf("plex", "jf:s", "emby:e")
        assertEquals("a", CopyChooser.choose(copies, listOf("jf:s"), order) { q[it.ratingKey] }.ratingKey)
        assertEquals("1", CopyChooser.choose(copies, listOf("plex"), order) { q[it.ratingKey] }.ratingKey)
        // A preferred source without a copy: the best quality (4K Dolby Vision beats 4K HDR10).
        assertEquals("104", CopyChooser.choose(listOf(plex, jf, emby), listOf("emby:other"), order) { q[it.ratingKey] }.ratingKey)
        assertEquals("104", CopyChooser.choose(copies, emptyList(), order) { q[it.ratingKey] }.ratingKey)
        // Nothing known about quality: the earlier source in the user's order.
        assertEquals("a", CopyChooser.choose(copies, emptyList(), listOf("jf:s", "plex", "emby:e")).ratingKey)
        assertEquals("1", CopyChooser.choose(copies, emptyList(), order).ratingKey)
    }

    @Test
    fun qualityOrder() {
        assertTrue(CopyChooser.score(CopyQuality("4k")) > CopyChooser.score(CopyQuality("1080", "Dolby Vision", 8, true, 90_000)))
        assertTrue(CopyChooser.score(CopyQuality("1080", "HDR10")) > CopyChooser.score(CopyQuality("1080", "HLG")))
        assertTrue(CopyChooser.score(CopyQuality("1080", null, 8)) > CopyChooser.score(CopyQuality("1080", null, 6, true)))
        assertTrue(CopyChooser.score(CopyQuality("1080", null, 6, true)) > CopyChooser.score(CopyQuality("1080", null, 6, false, 50_000)))
        assertTrue(CopyChooser.score(CopyQuality()) > CopyChooser.score(null))
        assertEquals("plex", CopyChooser.sourceIdOf("4f2a9c"))
        assertEquals("emby:e", CopyChooser.sourceIdOf("emby:e"))
    }
}
