package com.example.plexsync.ui

import com.example.plexsync.PlexItem
import com.example.plexsync.ui.search.SearchResults
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchResultsTest {

    private fun item(key: String, type: String) = PlexItem(key, key, type)

    @Test
    fun episodesGoAfterTitlesInPlexOrder() {
        val plexOrder = listOf(
            item("show1", "show"), item("ep1", "episode"), item("show2", "show"),
            item("ep2", "episode"), item("movie", "movie"), item("season", "season")
        )
        val g = SearchResults.group(plexOrder)
        assertEquals(listOf("show1", "show2", "movie", "season"), g.titles.map { it.ratingKey })
        assertEquals(listOf("ep1", "ep2"), g.episodes.map { it.ratingKey })
    }

    @Test
    fun empty() {
        val g = SearchResults.group(emptyList())
        assertEquals(0, g.titles.size + g.episodes.size)
    }
}
