package com.kruxsys.klex.ui.seerr

import android.text.format.DateUtils
import com.kruxsys.klex.PlexItem
import com.kruxsys.klex.R
import com.kruxsys.klex.seerr.MediaStatus
import com.kruxsys.klex.seerr.RequestStatus
import com.kruxsys.klex.seerr.SeerrApi
import com.kruxsys.klex.seerr.SeerrFormat
import com.kruxsys.klex.seerr.SeerrRequest
import com.kruxsys.klex.seerr.SeerrTitle
import java.time.Instant

/** Seerr titles and requests as the app's cards, and the words and colours for their state. */
object SeerrCards {
    private const val KEY_PREFIX = "seerr:"

    // Badge colours (colour resources): green on Plex, blue on its way, amber waiting for approval, red refused.
    private val GREEN = R.color.status_available
    private val BLUE = R.color.status_requested
    private val AMBER = R.color.status_pending
    private val RED = R.color.status_refused

    /** A card for [t]; [status] is the title's current MediaStatus (SeerrApi.statusOf). */
    fun item(t: SeerrTitle, status: Int = t.status, caption: String? = null): PlexItem {
        val (badge, color) = statusBadge(status) ?: (null to null)
        return PlexItem(
            ratingKey = KEY_PREFIX + t.key,
            title = t.title,
            type = if (t.isMovie) "movie" else "show",
            year = t.year,
            imageUrl = SeerrApi.posterUrl(t.posterPath) ?: "",
            caption = caption ?: SeerrFormat.caption(t.year, t.isMovie, t.voteAverage),
            // The whole "Partly available" doesn't fit a phone's card
            badge = if (status == MediaStatus.PARTIALLY_AVAILABLE) "Partial" else badge,
            badgeColor = color
        )
    }

    /** A request's card: the title with the request's state (and who asked, for [showWho]); [short] on narrow cards. */
    fun item(r: SeerrRequest, t: SeerrTitle, showWho: Boolean, short: Boolean): PlexItem {
        val (label, color) = requestBadge(r)
        val caption = listOfNotNull(
            if (showWho) r.requestedByName else null,
            seasonsLabel(r.seasons, short).takeIf { r.mediaType == "tv" },
            r.createdAt?.let(::ago)
        ).joinToString(" · ")
        return item(t, caption = caption).copy(badge = label, badgeColor = color)
    }

    /** "movie:603" back from a card made here, or null for any other card. */
    fun titleKey(item: PlexItem): Pair<String, Int>? {
        if (!item.ratingKey.startsWith(KEY_PREFIX)) return null
        val (type, id) = item.ratingKey.removePrefix(KEY_PREFIX).split(':').takeIf { it.size == 2 } ?: return null
        return type to (id.toIntOrNull() ?: return null)
    }

    /** The badge for a title's state, or null when there's nothing to say (not requested). */
    fun statusBadge(status: Int): Pair<String, Int>? = when (status) {
        MediaStatus.AVAILABLE -> "Available" to GREEN
        MediaStatus.PARTIALLY_AVAILABLE -> "Partly available" to GREEN
        MediaStatus.PROCESSING -> "Requested" to BLUE
        MediaStatus.PENDING -> "Pending" to AMBER
        MediaStatus.BLOCKLISTED -> "Blocked" to RED
        else -> null
    }

    fun statusText(status: Int): String? = when (status) {
        MediaStatus.AVAILABLE -> "On Plex"
        MediaStatus.PARTIALLY_AVAILABLE -> "Partly on Plex"
        MediaStatus.PROCESSING -> "Requested · on its way"
        MediaStatus.PENDING -> "Requested · waiting for approval"
        MediaStatus.BLOCKLISTED -> "Blocked on this server"
        else -> null
    }

    fun requestBadge(r: SeerrRequest): Pair<String, Int> = when {
        r.mediaStatus == MediaStatus.AVAILABLE || r.status == RequestStatus.COMPLETED -> "Available" to GREEN
        r.status == RequestStatus.DECLINED -> "Declined" to RED
        r.status == RequestStatus.FAILED -> "Failed" to RED
        r.status == RequestStatus.PENDING -> "Pending" to AMBER
        r.mediaStatus == MediaStatus.PARTIALLY_AVAILABLE -> "Partial" to GREEN
        else -> "Approved" to BLUE
    }

    fun requestStatusText(r: SeerrRequest): String = when (r.status) {
        RequestStatus.PENDING -> "waiting for approval"
        RequestStatus.APPROVED -> "approved"
        RequestStatus.DECLINED -> "declined"
        RequestStatus.FAILED -> "failed"
        else -> "done"
    }

    /** "Season 2" / "Seasons 1–3" / "Seasons 1, 3, 5"; in [short] "S2" / "S1–3" / "S1, 3, 5". */
    fun seasonsLabel(seasons: List<Int>, short: Boolean = false): String? {
        if (seasons.isEmpty()) return null
        val contiguous = seasons.zipWithNext().all { (a, b) -> b == a + 1 }
        val numbers = if (contiguous && seasons.size > 1) "${seasons.first()}–${seasons.last()}" else seasons.joinToString(", ")
        return (if (short) "S" else if (seasons.size == 1) "Season " else "Seasons ") + numbers
    }

    fun ago(iso: String): String? = runCatching {
        val ms = Instant.parse(iso).toEpochMilli()
        // "5 min. ago", "Nov 21"; the year only when it isn't this one
        DateUtils.getRelativeTimeSpanString(ms, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL).toString()
    }.getOrNull()
}
