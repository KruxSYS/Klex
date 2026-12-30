package com.kruxsys.klex.ui.details

import com.kruxsys.klex.PlexDetailsParser
import com.kruxsys.klex.PlexPerson
import com.kruxsys.klex.PlexRating
import java.util.Locale
import kotlin.math.roundToInt

/** Text for the Details header. Pure, so it is unit tested. */
object DetailsFormat {
    const val SEP = "  ·  "
    const val MAX_RATINGS = 3

    /** "Critics 87%", "Audience 91%", "IMDb 7.8", "TMDB 78%", or "★ 7.8" for an unknown source. */
    fun ratingLabel(r: PlexRating): String {
        val image = r.image.orEmpty().lowercase()
        return when (PlexDetailsParser.ratingSource(r.image)) {
            "rottentomatoes" -> if (r.type == "critic" || image.contains(".ripe") || image.contains(".rotten")) {
                "Critics ${percent(r.value)}"
            } else {
                "Audience ${percent(r.value)}"
            }
            "imdb" -> "IMDb ${oneDecimal(r.value)}"
            "themoviedb" -> "TMDB ${percent(r.value)}"
            else -> "★ ${oneDecimal(r.value)}"
        }
    }

    /** Critic scores first, then audience ones, one label per text, at most [max]. */
    fun ratingLabels(ratings: List<PlexRating>, max: Int = MAX_RATINGS): List<String> =
        ratings.sortedBy { if (it.type == "critic") 0 else 1 }.map(::ratingLabel).distinct().take(max)

    /**
     * The people row: cast first, then directors and writers, labelled by job. ✅ One card per person: who wrote,
     * directed and played in it stood there three times.
     */
    fun castAndCrew(cast: List<PlexPerson>, directors: List<PlexPerson>, writers: List<PlexPerson>): List<PlexPerson> =
        (cast + directors.map { it.copy(role = "Director") } + writers.map { it.copy(role = "Writer") })
            .groupBy { it.name }
            .map { (_, same) -> same.first().copy(role = same.mapNotNull { it.role?.takeIf(String::isNotBlank) }.distinct().joinToString(" · ").ifEmpty { null }) }

    /** The viewer's own rating (Plex keeps 0..10, shown as 0..5 stars). */
    fun userRatingLabel(userRating: Double?): String? {
        val stars = userRating?.takeIf { it > 0 }?.let { it / 2.0 } ?: return null
        return "Your rating ★ ${if (stars % 1.0 == 0.0) stars.toInt().toString() else oneDecimal(stars)}"
    }

    /** "4K Dolby Vision", "1080p HDR10", "720p", "SD". */
    fun resolutionBadge(videoResolution: String?, hdrFormat: String?): String? {
        val res = videoResolution?.trim()?.takeIf { it.isNotEmpty() }?.let {
            when {
                it.equals("4k", ignoreCase = true) -> "4K"
                it.all(Char::isDigit) -> "${it}p"
                else -> it.uppercase(Locale.ROOT)
            }
        }
        return listOfNotNull(res, hdrFormat).joinToString(" ").ifEmpty { null }
    }

    /** "DD+ 7.1", "AAC Stereo", "TrueHD 7.1"; with [atmos] "TrueHD Atmos 7.1", "DD+ Atmos 5.1". */
    fun audioBadge(codec: String?, channels: Int?, atmos: Boolean = false): String? {
        val name = when (codec?.lowercase()) {
            null, "" -> null
            "eac3" -> "DD+"
            "ac3" -> "Dolby Digital"
            "truehd" -> "TrueHD"
            "dca", "dts" -> "DTS"
            "dca-ma", "dts-hd" -> "DTS-HD MA"
            "aac" -> "AAC"
            "flac" -> "FLAC"
            "opus" -> "Opus"
            "mp3" -> "MP3"
            else -> codec.uppercase(Locale.ROOT)
        }
        val layout = when (channels) {
            null, 0 -> null
            1 -> "Mono"
            2 -> "Stereo"
            6 -> "5.1"
            7 -> "6.1"
            8 -> "7.1"
            else -> "${channels}ch"
        }
        val label = name?.let { if (atmos) "$it Atmos" else it }
        return listOfNotNull(label, layout).joinToString(" ").ifEmpty { null }
    }

    /** "1h 12m left" / "42m left" for a title in progress, else null. */
    fun timeLeft(offsetMs: Long, durationMs: Long?): String? {
        val dur = durationMs ?: return null
        if (offsetMs <= 0L || dur <= 0L || offsetMs >= dur) return null
        val minutes = ((dur - offsetMs) / 60_000L).toInt().coerceAtLeast(1) // as the Home hero
        val h = minutes / 60
        val m = minutes % 60
        return if (h > 0) "${h}h ${m}m left" else "${m}m left"
    }

    /** Resume progress 0..1, or null when nothing is in progress. */
    fun progress(offsetMs: Long, durationMs: Long?): Float? {
        val dur = durationMs ?: return null
        if (offsetMs <= 0L || dur <= 0L) return null
        return (offsetMs.toFloat() / dur).coerceIn(0f, 1f)
    }

    fun seasonCount(n: Int?): String? = n?.takeIf { it > 0 }?.let { if (it == 1) "1 Season" else "$it Seasons" }

    fun episodeCount(n: Int?): String? = n?.takeIf { it > 0 }?.let { if (it == 1) "1 Episode" else "$it Episodes" }

    /** "Starring: A, B, C"; null when there's nobody. */
    fun peopleLine(label: String, people: List<PlexPerson>, max: Int = 3): String? =
        people.map { it.name }.distinct().take(max).takeIf { it.isNotEmpty() }?.let { "$label: ${it.joinToString(", ")}" }

    fun namesLine(label: String, names: List<String>, max: Int = 4): String? =
        names.distinct().take(max).takeIf { it.isNotEmpty() }?.let { "$label: ${it.joinToString(", ")}" }

    /** The non-blank parts joined with " · ". */
    fun join(vararg parts: String?): String = parts.filterNot { it.isNullOrBlank() }.joinToString(SEP)

    /** An extra's card subtitle: "Trailer", "Behind the Scenes"... */
    fun extraKind(extraType: Int?, subtype: String?): String? = when (extraType) {
        1 -> "Trailer"
        2 -> "Deleted Scene"
        3 -> "Interview"
        4 -> "Music Video"
        5 -> "Behind the Scenes"
        6 -> "Scene"
        7 -> "Live Music Video"
        8 -> "Lyric Music Video"
        9 -> "Concert"
        10 -> "Featurette"
        11 -> "Short"
        else -> subtype?.replaceFirstChar { it.uppercase() }
    }

    private fun percent(value: Double): String = "${(value * 10).roundToInt()}%"

    private fun oneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)
}
