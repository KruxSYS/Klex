package com.kruxsys.klex.ui.details

import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.PlexRating
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DetailsFormatTest {

    @Test
    fun ratingLabelsBySource() {
        assertEquals("Critics 87%", DetailsFormat.ratingLabel(PlexRating("rottentomatoes://image.rating.ripe", 8.7, "critic")))
        assertEquals("Critics 35%", DetailsFormat.ratingLabel(PlexRating("rottentomatoes://image.rating.rotten", 3.5, "critic")))
        assertEquals("Audience 91%", DetailsFormat.ratingLabel(PlexRating("rottentomatoes://image.rating.upright", 9.1, "audience")))
        assertEquals("Audience 40%", DetailsFormat.ratingLabel(PlexRating("rottentomatoes://image.rating.spilled", 4.0, "audience")))
        assertEquals("IMDb 6.4", DetailsFormat.ratingLabel(PlexRating("imdb://image.rating", 6.4, "audience")))
        assertEquals("TMDB 66%", DetailsFormat.ratingLabel(PlexRating("themoviedb://image.rating", 6.6, "audience")))
        assertEquals("★ 8.7", DetailsFormat.ratingLabel(PlexRating(null, 8.7, "critic")))
    }

    @Test
    fun ratingLabelsCriticFirstAndCapped() {
        val ratings = listOf(
            PlexRating("imdb://image.rating", 6.4, "audience"),
            PlexRating("rottentomatoes://image.rating.ripe", 7.6, "critic"),
            PlexRating("rottentomatoes://image.rating.upright", 6.7, "audience"),
            PlexRating("themoviedb://image.rating", 6.6, "audience")
        )
        assertEquals(listOf("Critics 76%", "IMDb 6.4", "Audience 67%"), DetailsFormat.ratingLabels(ratings))
    }

    @Test
    fun userRating() {
        assertEquals("Your rating ★ 4", DetailsFormat.userRatingLabel(8.0))
        assertEquals("Your rating ★ 3.5", DetailsFormat.userRatingLabel(7.0))
        assertNull(DetailsFormat.userRatingLabel(null))
        assertNull(DetailsFormat.userRatingLabel(0.0))
    }

    @Test
    fun resolutionBadges() {
        assertEquals("4K HDR10", DetailsFormat.resolutionBadge("4k", "HDR10"))
        assertEquals("4K Dolby Vision", DetailsFormat.resolutionBadge("4k", "Dolby Vision"))
        assertEquals("1080p", DetailsFormat.resolutionBadge("1080", null))
        assertEquals("SD", DetailsFormat.resolutionBadge("sd", null))
        assertNull(DetailsFormat.resolutionBadge(null, null))
    }

    @Test
    fun audioBadges() {
        assertEquals("DD+ 7.1", DetailsFormat.audioBadge("eac3", 8))
        assertEquals("Dolby Digital 5.1", DetailsFormat.audioBadge("ac3", 6))
        assertEquals("AAC Stereo", DetailsFormat.audioBadge("aac", 2))
        assertEquals("5.1", DetailsFormat.audioBadge(null, 6))
        assertEquals("XYZ", DetailsFormat.audioBadge("xyz", null))
        assertNull(DetailsFormat.audioBadge(null, null))
    }

    @Test
    fun atmosAudioBadges() {
        assertEquals("TrueHD Atmos 7.1", DetailsFormat.audioBadge("truehd", 8, atmos = true))
        assertEquals("DD+ Atmos 5.1", DetailsFormat.audioBadge("eac3", 6, atmos = true))
        assertEquals("DD+ Atmos", DetailsFormat.audioBadge("eac3", null, atmos = true))
        assertEquals("TrueHD 7.1", DetailsFormat.audioBadge("truehd", 8, atmos = false))
        // Atmos names a codec's track; with no codec there's nothing to name.
        assertEquals("7.1", DetailsFormat.audioBadge(null, 8, atmos = true))
    }

    @Test
    fun oneCardPerPerson() {
        fun p(id: String?, name: String, role: String? = null) = PlexPerson(id, name, role, null)
        val people = DetailsFormat.castAndCrew(
            cast = listOf(p("1", "Ann", "Captain Rook"), p("2", "Ben", null)),
            directors = listOf(p("9", "Ann"), p("8", "Cleo")),
            writers = listOf(p("7", "Ann"), p("8", "Cleo"), p("6", "Dov"))
        )
        assertEquals(listOf("Ann" to "Captain Rook · Director · Writer", "Ben" to null, "Cleo" to "Director · Writer", "Dov" to "Writer"), people.map { it.name to it.role })
        assertEquals("1", people[0].id) // the cast id: it finds their other titles
    }

    @Test
    fun timeLeft() {
        assertEquals("57m left", DetailsFormat.timeLeft(2_069_711L, 5_546_560L))
        assertEquals("1h 12m left", DetailsFormat.timeLeft(60_000L, 73 * 60_000L))
        assertEquals("1m left", DetailsFormat.timeLeft(99_000L, 100_000L))
        assertNull(DetailsFormat.timeLeft(0L, 5_000_000L))
        assertNull(DetailsFormat.timeLeft(1_000L, null))
        assertNull(DetailsFormat.timeLeft(6_000_000L, 5_000_000L))
    }

    @Test
    fun counts() {
        assertEquals("1 Season", DetailsFormat.seasonCount(1))
        assertEquals("15 Seasons", DetailsFormat.seasonCount(15))
        assertNull(DetailsFormat.seasonCount(0))
        assertEquals("578 Episodes", DetailsFormat.episodeCount(578))
    }

    @Test
    fun peopleLines() {
        val cast = listOf("A", "B", "C", "D").map { PlexPerson(null, it, null, null) }
        assertEquals("Starring: A, B, C", DetailsFormat.peopleLine("Starring", cast))
        assertNull(DetailsFormat.peopleLine("Director", emptyList()))
        assertEquals("Genres: Comedy, Family", DetailsFormat.namesLine("Genres", listOf("Comedy", "Family")))
    }

    @Test
    fun joinSkipsBlanks() {
        assertEquals("2016  ·  1h 32m  ·  PG", DetailsFormat.join("2016", null, "1h 32m", "", "PG"))
    }

    @Test
    fun extraKinds() {
        assertEquals("Trailer", DetailsFormat.extraKind(1, "trailer"))
        assertEquals("Behind the Scenes", DetailsFormat.extraKind(5, null))
        assertEquals("Odd", DetailsFormat.extraKind(null, "odd"))
    }
}
