package com.example.plexsync.playback

import com.example.plexsync.PlexEpisode
import com.example.plexsync.PlexPlaybackMeta
import com.example.plexsync.PlexSeason
import com.example.plexsync.playback.NextEpisodeResolver.Companion.nextEpisodeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextEpisodeTest {

    private fun ep(key: String, season: Int, index: Int) =
        PlexEpisode(key, "E$index", season, index, thumb = null, isWatched = false)

    private fun meta(key: String, season: Int?, index: Int?, type: String = "episode") = PlexPlaybackMeta(
        ratingKey = key, type = type, title = "t", durationMs = null, mediaContainer = null, videoCodec = null,
        audioCodec = null, partKey = null, partId = null, viewOffsetMs = null, viewedBefore = null,
        parentRatingKey = "season$season", grandparentRatingKey = "show", parentIndex = season, index = index
    )

    private val episodes = mapOf(
        "season0" to listOf(ep("s0e1", 0, 1)),
        "season1" to listOf(ep("101", 1, 1), ep("102", 1, 2), ep("103", 1, 3)),
        "season2" to emptyList(),
        "season3" to listOf(ep("301", 3, 1))
    )
    private val seasons = listOf(
        PlexSeason("season3", "S3", 3), PlexSeason("season0", "Specials", 0),
        PlexSeason("season1", "S1", 1), PlexSeason("season2", "S2", 2)
    )

    private fun next(m: PlexPlaybackMeta) =
        nextEpisodeKey(m, { episodes[it].orEmpty() }, { seasons })

    @Test
    fun nextInSameSeason() = assertEquals("102", next(meta("101", 1, 1)))

    @Test
    fun skipsEmptySeasonsInOrder() = assertEquals("301", next(meta("103", 1, 3)))

    @Test
    fun lastEpisodeOfShowHasNoNext() = assertNull(next(meta("301", 3, 1)))

    @Test
    fun neverRollsIntoSpecials() {
        // From a special, the next is the first regular season, never season 0 again.
        assertEquals("101", next(meta("s0e1", 0, 1)))
    }

    @Test
    fun unknownKeyFallsBackToEpisodeNumber() {
        assertEquals("103", next(meta("gone", 1, 2)))
    }

    @Test
    fun moviesHaveNoNext() = assertNull(next(meta("101", 1, 1, type = "movie")))
}
