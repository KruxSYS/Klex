package com.kruxsys.klex.seerr

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A cast member as Seerr (TMDB) lists them. */
data class SeerrPerson(val id: Int, val name: String, val role: String?, val profilePath: String?)

/** Scores from Seerr's ratings endpoints: Rotten Tomatoes critics/audience (%), IMDb (out of 10). */
data class SeerrRatings(val rtCritics: Int?, val rtAudience: Int?, val imdb: Double?) {
    val isEmpty: Boolean get() = rtCritics == null && rtAudience == null && imdb == null
}

/**
 * Pure helpers for Seerr titles: what Discover's hero, its cards and a title's page show, and the parts
 * of Seerr's (TMDB's) JSON they come from. Tested in SeerrFormatTest.
 */
object SeerrFormat {

    const val CAST_MAX = 20

    /** Seerr's own words for an error; the app's stand-in for a silent one already names it ("Seerr error (HTTP 502)"). */
    fun errorLine(message: String?): String = message.orEmpty().let { if (it.startsWith("Seerr")) it else "Seerr said: $it" }

    /** A card's caption: "2023 · Movie · ★ 7.4", or in [short] "2023 · ★ 7.4" ("Movie" when that says nothing). */
    fun caption(year: Int?, isMovie: Boolean, vote: Double?, short: Boolean = false): String {
        val kind = if (isMovie) "Movie" else "Series"
        return listOfNotNull(year?.toString(), kind.takeIf { !short }, stars(vote)).joinToString(" · ").ifEmpty { kind }
    }

    /** The hero and header meta line: "2023 · 2h 6m · ★ 7.4 · PG-13" or "2021 · 3 Seasons · ★ 8.1 · TV-MA". */
    fun metaLine(year: Int?, isMovie: Boolean, runtimeMin: Int?, seasonCount: Int?, vote: Double?, certification: String?): String =
        listOfNotNull(
            year?.toString(),
            if (isMovie) runtimeMin?.let(::runtime) else seasonCount?.let(::seasonsText),
            stars(vote),
            certification
        ).joinToString(" · ")

    /** "★ 7.4"; nothing for no votes (TMDB sends 0 for unrated). */
    fun stars(vote: Double?): String? = vote?.takeIf { it > 0.0 }?.let { String.format(Locale.US, "★ %.1f", it) }

    /** "2h 6m", "45m"; null for nothing. */
    fun runtime(minutes: Int?): String? {
        val m = minutes?.takeIf { it > 0 } ?: return null
        return if (m < 60) "${m}m" else if (m % 60 == 0) "${m / 60}h" else "${m / 60}h ${m % 60}m"
    }

    fun seasonsText(n: Int): String? = when {
        n <= 0 -> null
        n == 1 -> "1 Season"
        else -> "$n Seasons"
    }

    /** "Critics 93%   Audience 88%   IMDb 7.8", worded as on Details; null when there's nothing. */
    fun ratingsLine(r: SeerrRatings?): String? {
        if (r == null || r.isEmpty) return null
        return listOfNotNull(
            r.rtCritics?.let { "Critics $it%" },
            r.rtAudience?.let { "Audience $it%" },
            r.imdb?.let { String.format(Locale.US, "IMDb %.1f", it) }
        ).joinToString("   ")
    }

    /** "Genres · Director … · Starring …" lines for the header, each only when known. */
    fun creditLines(genres: List<String>, directors: List<String>, isMovie: Boolean, cast: List<SeerrPerson>): List<String> = listOfNotNull(
        genres.take(4).joinToString(", ").ifBlank { null }?.let { "Genres: $it" },
        directors.take(3).joinToString(", ").ifBlank { null }?.let { (if (isMovie) "Director: " else "Created by: ") + it },
        cast.take(4).joinToString(", ") { it.name }.ifBlank { null }?.let { "Starring: $it" }
    )

    /** The year of an ISO date ("2023-07-21"). */
    fun year(date: String?): Int? = date?.takeIf { it.length >= 4 }?.substring(0, 4)?.toIntOrNull()

    // ------------------- from Seerr's JSON -------------------

    /**
     * The age rating: the US one first, else the first country that has one. Movies: `releases.results[]
     * .release_dates[].certification` (theatrical first); series: `contentRatings.results[].rating`.
     */
    fun certification(j: JSONObject, isMovie: Boolean): String? {
        if (isMovie) {
            val results = j.optJSONObject("releases")?.optJSONArray("results").objects()
            fun certOf(country: JSONObject): String? {
                val dates = country.optJSONArray("release_dates").objects()
                return (dates.filter { it.optInt("type") == 3 } + dates)
                    .firstNotNullOfOrNull { it.str("certification") }
            }
            return results.firstOrNull { it.str("iso_3166_1") == "US" }?.let(::certOf)
                ?: results.firstNotNullOfOrNull(::certOf)
        }
        val results = j.optJSONObject("contentRatings")?.optJSONArray("results").objects()
        return results.firstOrNull { it.str("iso_3166_1") == "US" }?.str("rating")
            ?: results.firstNotNullOfOrNull { it.str("rating") }
    }

    /** Billed cast, in billing order, at most [max]. */
    fun cast(j: JSONObject, max: Int = CAST_MAX): List<SeerrPerson> =
        j.optJSONObject("credits")?.optJSONArray("cast").objects()
            .sortedBy { if (it.has("order")) it.optInt("order") else Int.MAX_VALUE }
            .mapNotNull { c ->
                SeerrPerson(
                    id = c.optInt("id"),
                    name = c.str("name") ?: return@mapNotNull null,
                    role = c.str("character"),
                    profilePath = c.str("profilePath")
                )
            }
            .distinctBy { it.id }
            .take(max)

    /** A movie's directors; a series' creators. */
    fun directors(j: JSONObject, isMovie: Boolean): List<String> =
        if (isMovie) {
            j.optJSONObject("credits")?.optJSONArray("crew").objects()
                .filter { it.str("job") == "Director" }.mapNotNull { it.str("name") }.distinct()
        } else {
            j.optJSONArray("createdBy").objects().mapNotNull { it.str("name") }.distinct()
        }

    /** The first YouTube trailer (else teaser) in `relatedVideos`, as a watch URL. */
    fun trailerUrl(j: JSONObject): String? {
        val videos = j.optJSONArray("relatedVideos").objects().filter { it.str("site").equals("YouTube", ignoreCase = true) }
        val pick = videos.firstOrNull { it.str("type") == "Trailer" } ?: videos.firstOrNull { it.str("type") == "Teaser" }
            ?: return null
        val key = pick.str("key")?.takeIf { k -> k.all { it.isLetterOrDigit() || it == '-' || it == '_' } }
        return if (key != null) "https://www.youtube.com/watch?v=$key" else pick.str("url")?.takeIf { it.startsWith("https://") }
    }

    /**
     * Ratings from `/movie/{id}/ratingscombined` (`{rt:{…}, imdb:{…}}`), or the Rotten Tomatoes object
     * alone that `/movie/{id}/ratings` and `/tv/{id}/ratings` return.
     */
    fun ratings(j: JSONObject?): SeerrRatings? {
        if (j == null) return null
        val rt = j.optJSONObject("rt") ?: j.takeIf { it.has("criticsScore") || it.has("audienceScore") }
        val imdb = j.optJSONObject("imdb")
        return SeerrRatings(
            rtCritics = rt?.score("criticsScore"),
            rtAudience = rt?.score("audienceScore"),
            imdb = imdb?.let { i -> i.optDouble("criticsScore").takeIf { !it.isNaN() && it > 0 } }
        ).takeIf { !it.isEmpty }
    }

    private fun JSONObject.score(name: String): Int? = if (has(name) && !isNull(name)) optInt(name, -1).takeIf { it >= 0 } else null

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONObject.str(name: String): String? =
        if (!has(name) || isNull(name)) null else optString(name).takeIf { it.isNotBlank() }
}
