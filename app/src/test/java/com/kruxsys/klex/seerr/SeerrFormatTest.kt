package com.kruxsys.klex.seerr

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SeerrFormatTest {

    private fun fixture(name: String): JSONObject =
        JSONObject(javaClass.classLoader!!.getResourceAsStream("seerr/$name")?.bufferedReader()?.readText() ?: error("missing $name"))

    @Test
    fun captionAndMetaLine() {
        assertEquals("2023 · Movie · ★ 7.4", SeerrFormat.caption(2023, true, 7.44))
        assertEquals("Series", SeerrFormat.caption(null, false, 0.0))
        assertEquals("Seerr error (HTTP 502)", SeerrFormat.errorLine("Seerr error (HTTP 502)"))
        assertEquals("Seerr said: No quota left", SeerrFormat.errorLine("No quota left"))
        assertEquals("2023 · ★ 7.4", SeerrFormat.caption(2023, true, 7.44, short = true))
        assertEquals("Series", SeerrFormat.caption(null, false, 0.0, short = true))
        assertEquals("2023 · 2h 6m · ★ 7.4 · R", SeerrFormat.metaLine(2023, true, 126, null, 7.4, "R"))
        assertEquals("2021 · 3 Seasons · TV-MA", SeerrFormat.metaLine(2021, false, 45, 3, 0.0, "TV-MA"))
        assertEquals("2020 · 1 Season", SeerrFormat.metaLine(2020, false, null, 1, null, null))
    }

    @Test
    fun runtimesAndSeasons() {
        assertEquals("45m", SeerrFormat.runtime(45))
        assertEquals("2h", SeerrFormat.runtime(120))
        assertEquals("2h 6m", SeerrFormat.runtime(126))
        assertNull(SeerrFormat.runtime(0))
        assertNull(SeerrFormat.runtime(null))
        assertNull(SeerrFormat.seasonsText(0))
        assertEquals("1 Season", SeerrFormat.seasonsText(1))
    }

    @Test
    fun movieCertificationPrefersUsTheatrical() {
        assertEquals("R", SeerrFormat.certification(fixture("movie.json"), isMovie = true))
        // No US entry: the first country that has one.
        val noUs = JSONObject("""{"releases":{"results":[{"iso_3166_1":"FR","release_dates":[{"certification":""}]},{"iso_3166_1":"GB","release_dates":[{"certification":"12A"}]}]}}""")
        assertEquals("12A", SeerrFormat.certification(noUs, isMovie = true))
        assertNull(SeerrFormat.certification(JSONObject("{}"), isMovie = true))
    }

    @Test
    fun seriesCertificationPrefersUs() {
        assertEquals("TV-MA", SeerrFormat.certification(fixture("tv.json"), isMovie = false))
    }

    @Test
    fun castIsBilledUniqueAndNamed() {
        val cast = SeerrFormat.cast(fixture("movie.json"))
        assertEquals(listOf("Lead Actor", "Second Billed"), cast.map { it.name })
        assertEquals("Hero", cast[0].role)
        assertEquals("/a.jpg", cast[0].profilePath)
        assertEquals(1, SeerrFormat.cast(fixture("movie.json"), max = 1).size)
    }

    @Test
    fun directorsAndCreators() {
        assertEquals(listOf("Some Director"), SeerrFormat.directors(fixture("movie.json"), isMovie = true))
        assertEquals(listOf("Show Creator"), SeerrFormat.directors(fixture("tv.json"), isMovie = false))
    }

    @Test
    fun trailerIsTheYoutubeTrailerAndSafe() {
        assertEquals("https://www.youtube.com/watch?v=trailerKey_1-a", SeerrFormat.trailerUrl(fixture("movie.json")))
        // A key that isn't a plain id and a non-https url: no trailer.
        assertNull(SeerrFormat.trailerUrl(fixture("tv.json")))
        assertNull(SeerrFormat.trailerUrl(JSONObject("{}")))
    }

    @Test
    fun ratingsFromBothShapes() {
        val combined = SeerrFormat.ratings(fixture("ratingscombined.json"))!!
        assertEquals(93, combined.rtCritics)
        assertEquals(88, combined.rtAudience)
        assertEquals(7.8, combined.imdb!!, 0.001)
        assertEquals("Critics 93%   Audience 88%   IMDb 7.8", SeerrFormat.ratingsLine(combined))

        val rt = SeerrFormat.ratings(fixture("ratings_rt.json"))!!
        assertEquals(0, rt.rtCritics)
        assertEquals(75, rt.rtAudience)
        assertNull(rt.imdb)

        assertNull(SeerrFormat.ratings(JSONObject("{}")))
        assertNull(SeerrFormat.ratingsLine(null))
    }

    @Test
    fun creditLinesOnlyWhatIsKnown() {
        val cast = SeerrFormat.cast(fixture("movie.json"))
        val lines = SeerrFormat.creditLines(listOf("Drama", "History"), listOf("Some Director"), true, cast)
        assertEquals(listOf("Genres: Drama, History", "Director: Some Director", "Starring: Lead Actor, Second Billed"), lines)
        assertTrue(SeerrFormat.creditLines(emptyList(), emptyList(), true, emptyList()).isEmpty())
        assertEquals(listOf("Created by: Show Creator"), SeerrFormat.creditLines(emptyList(), listOf("Show Creator"), false, emptyList()))
    }

    @Test
    fun yearOfDate() {
        assertEquals(2023, SeerrFormat.year("2023-07-21"))
        assertNull(SeerrFormat.year(""))
        assertNull(SeerrFormat.year(null))
    }
}
