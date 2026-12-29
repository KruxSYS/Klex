package com.kruxsys.klex.playback

import com.kruxsys.klex.PlexEpisode
import com.kruxsys.klex.PlexItem
import org.junit.Assert.assertEquals
import org.junit.Test

class ItemTitleTest {
    @Test
    fun aMovieIsItsTitleYearAndLength() {
        val m = PlexItem("1", "Open Water", "movie", year = 2025, durationMs = 7_380_000L, art = "/art", thumb = "/poster")
        assertEquals(ItemTitle("Open Water", "2025  ·  2h 3m", "/art"), ItemTitle.of(m))
        // A poster is never stretched over the screen.
        assertEquals(null, ItemTitle.of(m.copy(art = null)).art)
        assertEquals("", ItemTitle.of(PlexItem("1", "Open Water", "movie")).subtitle)
    }

    @Test
    fun anEpisodeIsItsShowThenNumberAndTitle() {
        val e = PlexItem("1", "Pilot", "episode", grandparentTitle = "Harbour", parentIndex = 1, index = 2, thumb = "/still", art = "/art")
        assertEquals(ItemTitle("Harbour", "S1 E2  ·  Pilot", "/still"), ItemTitle.of(e))
        val next = PlexEpisode("2", "Tide", 1, 3, thumb = "/still3", isWatched = false)
        assertEquals(ItemTitle("Harbour", "S1 E3  ·  Tide", "/still3"), ItemTitle.of(next, "Harbour"))
        // Without the show's name the episode still has a title.
        assertEquals(ItemTitle("Tide", "S1 E3", "/still3"), ItemTitle.of(next, null))
        assertEquals("Harbour" to "Tide", ItemTitle.of(next.copy(seasonIndex = null, episodeIndex = null), "Harbour").let { it.title to it.subtitle })
    }
}
